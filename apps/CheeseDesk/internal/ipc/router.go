package ipc

import (
	"encoding/json"
	"fmt"
	"reflect"

	"github.com/cheeseim/cheesedesk/internal/config"
	"github.com/cheeseim/cheesedesk/internal/core"
)

func (s *Server) dispatch(req Request) Response {
	result, code, err := s.route(req.Method, req.Params)
	if err != nil {
		if code == "" {
			code = "internal"
		}
		bridgeErr := core.ExtractBridgeError(err)
		msg := bridgeErr.Message
		if msg == "" {
			msg = err.Error()
		}
		return Response{
			ID: req.ID,
			Error: &RPCError{
				Code:       code,
				ErrorCode:  bridgeErr.Code,
				ErrorName:  bridgeErr.ErrorName,
				RequestID:  bridgeErr.RequestID,
				HTTPStatus: bridgeErr.HTTPStatus,
				Kind:       bridgeErr.Kind,
				Message:    msg,
			},
		}
	}
	encoded, encErr := encodeResult(result)
	if encErr != nil {
		return Response{
			ID:    req.ID,
			Error: &RPCError{Code: "encode_failed", Message: encErr.Error()},
		}
	}
	return Response{
		ID:     req.ID,
		Result: encoded,
	}
}

// encodeResult 将 Go 返回值序列化为稳定 JSON：nil 切片统一归一化为 []，保留 0/false/"" 等合法零值。
func encodeResult(v any) (json.RawMessage, error) {
	if v == nil {
		return json.RawMessage("null"), nil
	}
	rv := reflect.ValueOf(v)
	if rv.Kind() == reflect.Slice && rv.IsNil() {
		return json.RawMessage("[]"), nil
	}
	b, err := json.Marshal(v)
	if err != nil {
		return nil, err
	}
	return json.RawMessage(b), nil
}

func decodeParams[T any](raw json.RawMessage) (T, error) {
	var out T
	if len(raw) == 0 {
		return out, nil
	}
	if err := json.Unmarshal(raw, &out); err != nil {
		return out, fmt.Errorf("invalid params: %w", err)
	}
	return out, nil
}

func (s *Server) route(method string, raw json.RawMessage) (any, string, error) {
	switch method {
	case "system.ping":
		return map[string]any{"pong": true}, "", nil
	case "system.shutdown":
		if s.onShutdown != nil {
			go s.onShutdown()
		}
		return map[string]any{"ok": true}, "", nil

	// Auth
	case "auth.getDefaults":
		return s.rt.GetAuthDefaults(), "", nil
	case "auth.getSession":
		return s.rt.GetSession(), "", nil
	case "auth.loginWithPhone":
		p, err := decodeParams[core.PhoneLoginRequest](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		res, err := s.rt.LoginWithPhone(p)
		return res, "auth_failed", err
	case "auth.loginWithToken":
		p, err := decodeParams[core.TokenLoginRequest](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		res, err := s.rt.LoginWithToken(p)
		return res, "auth_failed", err
	case "auth.reconnect":
		res, err := s.rt.Reconnect()
		return res, "reconnect_failed", err
	case "auth.logout":
		return map[string]any{"ok": true}, "logout_failed", s.rt.Logout()

	// Chat
	case "chat.listConversations":
		res, err := s.rt.ListConversations()
		return res, "chat_error", err
	case "chat.openConversation":
		p, err := decodeParams[struct {
			ConversationID string `json:"conversationId"`
			Limit          int    `json:"limit"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		res, err := s.rt.OpenConversation(p.ConversationID, p.Limit)
		return res, "chat_error", err
	case "chat.loadOlderMessages":
		p, err := decodeParams[struct {
			ConversationID string `json:"conversationId"`
			BeforeSeq      int64  `json:"beforeSeq"`
			Limit          int    `json:"limit"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		res, err := s.rt.LoadOlderMessages(p.ConversationID, p.BeforeSeq, p.Limit)
		return res, "chat_error", err
	case "chat.sendText":
		p, err := decodeParams[struct {
			ConversationID string `json:"conversationId"`
			Text           string `json:"text"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		res, err := s.rt.SendText(p.ConversationID, p.Text)
		return res, "chat_error", err
	case "chat.sendMediaFile":
		p, err := decodeParams[struct {
			ConversationID string `json:"conversationId"`
			FilePath       string `json:"filePath"`
			MediaType      string `json:"mediaType"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		res, err := s.rt.SendMediaFile(p.ConversationID, p.FilePath, p.MediaType)
		return res, "chat_error", err
	case "chat.sendMediaBytes":
		p, err := decodeParams[struct {
			ConversationID string `json:"conversationId"`
			FileName       string `json:"fileName"`
			MimeType       string `json:"mimeType"`
			MediaType      string `json:"mediaType"`
			DataBase64     string `json:"dataBase64"`
			Width          int    `json:"width"`
			Height         int    `json:"height"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		res, err := s.rt.SendMediaBytes(
			p.ConversationID, p.FileName, p.MimeType, p.MediaType, p.DataBase64, p.Width, p.Height)
		return res, "chat_error", err
	case "chat.getMediaDownloadUrl":
		p, err := decodeParams[struct {
			MediaID string `json:"mediaId"`
			Variant string `json:"variant"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		url, err := s.rt.GetMediaDownloadURL(p.MediaID, p.Variant)
		return map[string]any{"downloadUrl": url}, "chat_error", err
	case "chat.batchGetMediaDownloadUrls":
		p, err := decodeParams[struct {
			MediaIDs []string `json:"mediaIds"`
			Variant  string   `json:"variant"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		urls, err := s.rt.BatchGetMediaDownloadURLs(p.MediaIDs, p.Variant)
		return urls, "chat_error", err
	case "chat.markRead":
		p, err := decodeParams[struct {
			ConversationID string `json:"conversationId"`
			ReadSeq        int64  `json:"readSeq"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "chat_error", s.rt.MarkRead(p.ConversationID, p.ReadSeq)
	case "chat.revokeMessage":
		p, err := decodeParams[struct {
			ConversationID string `json:"conversationId"`
			ServerMsgID    string `json:"serverMsgId"`
			Reason         string `json:"reason"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "chat_error", s.rt.RevokeMessage(p.ConversationID, p.ServerMsgID, p.Reason)
	case "chat.sendTyping":
		p, err := decodeParams[struct {
			ConversationID string `json:"conversationId"`
			Starting       bool   `json:"starting"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "chat_error", s.rt.SendTyping(p.ConversationID, p.Starting)
	case "chat.setActiveConversation":
		p, err := decodeParams[struct {
			ConversationID string `json:"conversationId"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		s.rt.SetActiveConversation(p.ConversationID)
		return map[string]any{"ok": true}, "", nil
	case "chat.deleteConversation":
		p, err := decodeParams[struct {
			ConversationID string `json:"conversationId"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "chat_error", s.rt.DeleteConversation(p.ConversationID)
	case "chat.setConversationPinned":
		p, err := decodeParams[struct {
			ConversationID string `json:"conversationId"`
			Pinned         bool   `json:"pinned"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "chat_error", s.rt.SetConversationPinned(p.ConversationID, p.Pinned)
	case "chat.setConversationReceiveOpt":
		p, err := decodeParams[struct {
			ConversationID string `json:"conversationId"`
			ReceiveOpt     int    `json:"receiveOpt"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "chat_error", s.rt.SetConversationReceiveOpt(p.ConversationID, p.ReceiveOpt)

	// Roster
	case "roster.get":
		return s.rt.GetRoster(), "", nil
	case "roster.refresh":
		res, err := s.rt.RefreshRoster()
		return res, "roster_error", err
	case "roster.addFriend":
		p, err := decodeParams[struct {
			FriendUserID string `json:"friendUserId"`
			Message      string `json:"message"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "roster_error", s.rt.AddFriend(p.FriendUserID, p.Message)
	case "roster.acceptFriendRequest":
		p, err := decodeParams[struct {
			FriendUserID string `json:"friendUserId"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "roster_error", s.rt.AcceptFriendRequest(p.FriendUserID)
	case "roster.rejectFriendRequest":
		p, err := decodeParams[struct {
			FriendUserID string `json:"friendUserId"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "roster_error", s.rt.RejectFriendRequest(p.FriendUserID)
	case "roster.cancelFriendRequest":
		p, err := decodeParams[struct {
			FriendUserID string `json:"friendUserId"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "roster_error", s.rt.CancelFriendRequest(p.FriendUserID)
	case "roster.listBlacklist":
		res, err := s.rt.ListBlacklist()
		return res, "roster_error", err
	case "roster.blockUser":
		p, err := decodeParams[struct {
			TargetUserID string `json:"targetUserId"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "roster_error", s.rt.BlockUser(p.TargetUserID)
	case "roster.unblockUser":
		p, err := decodeParams[struct {
			TargetUserID string `json:"targetUserId"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "roster_error", s.rt.UnblockUser(p.TargetUserID)
	case "roster.createGroup":
		p, err := decodeParams[struct {
			GroupName     string   `json:"groupName"`
			MemberUserIDs []string `json:"memberUserIds"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		res, err := s.rt.CreateGroup(p.GroupName, p.MemberUserIDs)
		return res, "roster_error", err
	case "roster.addGroupMembers":
		p, err := decodeParams[struct {
			GroupID string   `json:"groupId"`
			UserIDs []string `json:"userIds"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "roster_error", s.rt.AddGroupMembers(p.GroupID, p.UserIDs)
	case "roster.removeGroupMembers":
		p, err := decodeParams[struct {
			GroupID string   `json:"groupId"`
			UserIDs []string `json:"userIds"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "roster_error", s.rt.RemoveGroupMembers(p.GroupID, p.UserIDs)
	case "roster.dismissGroup":
		p, err := decodeParams[struct {
			GroupID string `json:"groupId"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "roster_error", s.rt.DismissGroup(p.GroupID)

	// Search
	case "search.messages":
		p, err := decodeParams[struct {
			Query          string `json:"query"`
			ConversationID string `json:"conversationId"`
			Limit          int    `json:"limit"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		res, err := s.rt.SearchMessages(p.Query, p.ConversationID, p.Limit)
		return res, "search_error", err

	// Settings
	case "settings.getPreferences":
		return s.rt.Preferences(), "", nil
	case "settings.savePreferences":
		p, err := decodeParams[config.Preferences](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		res, err := s.rt.SavePreferences(p)
		return res, "settings_error", err
	case "settings.getUserReceiveOption":
		res, err := s.rt.GetUserReceiveOption()
		return res, "settings_error", err
	case "settings.updateUserReceiveOption":
		p, err := decodeParams[struct {
			ReceiveOpt int `json:"receiveOpt"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "settings_error", s.rt.UpdateUserReceiveOption(p.ReceiveOpt)
	case "settings.updateNickname":
		p, err := decodeParams[struct {
			Nickname string `json:"nickname"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "settings_error", s.rt.UpdateNickname(p.Nickname)
	case "settings.kickoffAllDevices":
		return map[string]any{"ok": true}, "settings_error", s.rt.KickoffAllDevices()
	case "settings.kickoffDevice":
		p, err := decodeParams[struct {
			DeviceID string `json:"deviceId"`
		}](raw)
		if err != nil {
			return nil, "invalid_params", err
		}
		return map[string]any{"ok": true}, "settings_error", s.rt.KickoffDevice(p.DeviceID)
	case "settings.getDiagnostics":
		return s.rt.GetDiagnostics(), "", nil

	default:
		return nil, "method_not_found", fmt.Errorf("unknown method: %s", method)
	}
}

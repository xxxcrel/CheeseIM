package httpapi

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"sort"
	"testing"
	"time"

	"github.com/cheeseim/cheeseim-go-sdk/types"
)

func TestClientLogout(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		if r.URL.Path != "/api/auth/logout" {
			t.Fatalf("path = %q", r.URL.Path)
		}
		if got := r.Header.Get("Authorization"); got != "Bearer im-token-1" {
			t.Fatalf("Authorization = %q, want Bearer im-token-1", got)
		}
		return jsonResponse(map[string]any{"success": true}), nil
	})
	if err := client.Logout(context.Background(), "im-token-1"); err != nil {
		t.Fatalf("Logout() error = %v", err)
	}
}

func TestClientListFriends(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		if r.URL.Path != "/api/im/friends" {
			t.Fatalf("path = %q", r.URL.Path)
		}
		return jsonResponse([]map[string]any{{
			"friendId": "user-1",
			"remark":   "Alice",
		}}), nil
	})
	items, err := client.ListFriends(context.Background(), "token-1")
	if err != nil {
		t.Fatalf("ListFriends() error = %v", err)
	}
	if len(items) != 1 || items[0].DisplayName != "Alice" || items[0].UserID != "user-1" {
		t.Fatalf("unexpected friends = %#v", items)
	}
}

func TestClientListGroups(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		if r.URL.Path != "/api/im/groups" {
			t.Fatalf("path = %q", r.URL.Path)
		}
		return jsonResponse([]map[string]any{{
			"groupId":   "group-1",
			"groupName": "Crew",
			"avatarUrl": "https://example.invalid/group.png",
		}}), nil
	})
	items, err := client.ListGroups(context.Background(), "token-1")
	if err != nil {
		t.Fatalf("ListGroups() error = %v", err)
	}
	if len(items) != 1 || items[0].GroupName != "Crew" {
		t.Fatalf("unexpected groups = %#v", items)
	}
}

func TestClientListConversations(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		if r.URL.Path != "/api/im/conversations" || r.Method != http.MethodGet {
			t.Fatalf("path = %q", r.URL.Path)
		}
		return jsonResponse([]map[string]any{{
			"ownerUserId":        "user-1",
			"conversationId":     "c1:user-1:user-2",
			"conversationType":   1,
			"targetId":           "user-2",
			"receiveOpt":         0,
			"pinned":             false,
			"attachedInfo":       "",
			"groupAtType":        0,
			"autoCleanup":        false,
			"cleanupCycle":       int64(0),
			"latestCleanupTime":  int64(0),
			"createdAt":          int64(111),
			"updatedAt":          int64(222),
			"title":              "Alice",
			"subtitle":           "Direct conversation",
			"kind":               "direct",
			"lastMessagePreview": "hello",
			"lastMessageTime":    int64(321),
			"unreadCount":        2,
			"notification":       false,
		}}), nil
	})
	items, err := client.ListConversations(context.Background(), "token-1")
	if err != nil {
		t.Fatalf("ListConversations() error = %v", err)
	}
	if len(items) != 1 || items[0].Title != "Alice" || items[0].UnreadCount != 2 {
		t.Fatalf("unexpected conversations = %#v", items)
	}
}

func TestClientSyncControlEventsDecodesTypedPayloads(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		if r.URL.Path != "/api/im/conversations/control-events" || r.URL.Query().Get("cursor") != "41" || r.URL.Query().Get("limit") != "100" {
			t.Fatalf("url = %q", r.URL.String())
		}
		return jsonResponse(map[string]any{
			"events": []map[string]any{{
				"eventId": "read-1", "cursor": int64(42), "conversationId": "s:u1:u2", "type": 1,
				"payload": `{"conversationId":"s:u1:u2","readerId":"u2","readSeq":7,"updatedAt":123}`,
			}},
			"nextCursor": int64(42), "hasMore": false,
		}), nil
	})

	result, err := client.SyncControlEvents(context.Background(), "token-1", 41, 100)
	if err != nil {
		t.Fatalf("SyncControlEvents() error = %v", err)
	}
	if result.NextCursor != 42 || len(result.Events) != 1 || result.Events[0].Read == nil || result.Events[0].Read.ReadSeq != 7 {
		t.Fatalf("result = %#v", result)
	}
}

func TestClientSyncControlEventsDecodesMessageSendRejected(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		if r.URL.Path != "/api/im/conversations/control-events" {
			t.Fatalf("url = %q", r.URL.String())
		}
		return jsonResponse(map[string]any{
			"events": []map[string]any{{
				"eventId":        "rej-1",
				"cursor":         int64(88),
				"conversationId": "g:group1",
				"type":           7,
				"payload":        `{"conversationId":"g:group1","serverMsgId":"smsg_1","clientMsgId":"cmsg_1","senderId":"u1","code":1103,"permission":"NOT_MEMBER","reason":"not a group member","rejectedAt":1735368000000}`,
			}},
			"nextCursor": int64(88),
			"hasMore":    false,
		}), nil
	})

	result, err := client.SyncControlEvents(context.Background(), "token-1", 80, 100)
	if err != nil {
		t.Fatalf("SyncControlEvents() error = %v", err)
	}
	if result.NextCursor != 88 || len(result.Events) != 1 {
		t.Fatalf("result = %#v", result)
	}
	ev := result.Events[0]
	if ev.Type != types.ControlEventMessageSendRejected || ev.SendRejected == nil {
		t.Fatalf("event = %#v, want SendRejected decoded", ev)
	}
	rej := ev.SendRejected
	if rej.ConversationID != "g:group1" ||
		rej.ServerMsgID != "smsg_1" ||
		rej.ClientMsgID != "cmsg_1" ||
		rej.SenderID != "u1" ||
		rej.Code != 1103 ||
		rej.Permission != "NOT_MEMBER" ||
		rej.Reason != "not a group member" ||
		rej.RejectedAt != 1735368000000 {
		t.Fatalf("SendRejected = %#v", rej)
	}
}

func TestClientGetConversationMaxSeqs(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		if got := r.URL.Path; got != "/api/im/conversations/max-seqs" {
			t.Fatalf("path = %q", got)
		}
		return jsonResponse([]map[string]any{{
			"conversationId": "s:user-1:user-2",
			"maxSeq":         int64(11),
		}}), nil
	})
	items, err := client.GetConversationMaxSeqs(context.Background(), "token-1")
	if err != nil {
		t.Fatalf("GetConversationMaxSeqs() error = %v", err)
	}
	if len(items) != 1 || items[0].ConversationID != "s:user-1:user-2" || items[0].MaxSeq != 11 {
		t.Fatalf("unexpected max seqs = %#v", items)
	}
}

func TestClientGetConversationReadSnapshots(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		switch r.URL.Path {
		case "/api/im/conversations/read-snapshots":
			return jsonResponse([]map[string]any{
				{
					"conversationId":   "s:user-1:user-2",
					"readSeq":          int64(8),
					"maxSeq":           int64(11),
					"unreadCount":      int64(3),
					"peerDeliveredSeq": int64(10),
				},
				{
					"conversationId": "g:group-1",
					"readSeq":        int64(4),
					"maxSeq":         int64(5),
					"unreadCount":    int64(1),
				},
			}), nil
		case "/api/im/conversations/read-snapshots/page":
			if r.URL.Query().Get("cursor") != "200|s:user-1:user-2" || r.URL.Query().Get("limit") != "20" {
				t.Fatalf("unexpected page query = %q", r.URL.RawQuery)
			}
			return jsonResponse(map[string]any{
				"items": []map[string]any{{
					"conversationId":   "s:user-1:user-2",
					"readSeq":          int64(9),
					"maxSeq":           int64(11),
					"unreadCount":      int64(2),
					"peerDeliveredSeq": int64(11),
				}},
				"nextCursor": "100|g:group-1",
				"hasMore":    true,
			}), nil
		default:
			t.Fatalf("path = %q", r.URL.Path)
			return nil, nil
		}
	})
	items, err := client.GetConversationReadSnapshots(context.Background(), "token-1")
	if err != nil {
		t.Fatalf("GetConversationReadSnapshots() error = %v", err)
	}
	if len(items) != 2 || items[0].ReadSeq != 8 || items[0].UnreadCount != 3 || items[0].PeerDeliveredSeq != 10 || items[1].PeerDeliveredSeq != 0 {
		t.Fatalf("unexpected read snapshots = %#v", items)
	}

	page, err := client.GetConversationReadSnapshotsPage(context.Background(), "token-1", "200|s:user-1:user-2", 20)
	if err != nil {
		t.Fatalf("GetConversationReadSnapshotsPage() error = %v", err)
	}
	if !page.HasMore || page.NextCursor != "100|g:group-1" || len(page.Items) != 1 || page.Items[0].PeerDeliveredSeq != 11 {
		t.Fatalf("unexpected read snapshot page = %#v", page)
	}
}

func TestClientSyncConversations(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		if got := r.URL.Path; got != "/api/im/conversations/sync/incremental" {
			t.Fatalf("path = %q", got)
		}
		if r.URL.Query().Get("versionId") != "v1" || r.URL.Query().Get("version") != "2" || r.URL.Query().Get("idHash") != "88" {
			t.Fatalf("query = %s", r.URL.RawQuery)
		}
		return jsonResponse(map[string]any{
			"versionId": "v1",
			"version":   int64(3),
			"idHash":    int64(99),
			"full":      false,
			"update": []map[string]any{{
				"conversationId": "s:user-1:user-2",
				"targetId":       "user-2",
				"title":          "Alice",
			}},
			"delete": []string{"s:user-1:user-3"},
		}), nil
	})

	result, err := client.SyncConversations(context.Background(), "token-1", types.ConversationSyncCursor{
		VersionID: "v1",
		Version:   2,
		IDHash:    88,
	})
	if err != nil {
		t.Fatalf("SyncConversations() error = %v", err)
	}
	if result.Version != 3 || result.IDHash != 99 || len(result.Update) != 1 || result.Update[0].Title != "Alice" {
		t.Fatalf("unexpected result = %#v", result)
	}
	if len(result.Delete) != 1 || result.Delete[0] != "s:user-1:user-3" {
		t.Fatalf("delete = %#v", result.Delete)
	}
}

func TestClientDeleteConversation(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		if r.Method != http.MethodDelete || r.URL.Path != "/api/im/conversations/s:user-1:user-2" {
			t.Fatalf("unexpected request %s %s", r.Method, r.URL.Path)
		}
		if got := r.Header.Get("Authorization"); got != "Bearer token-1" {
			t.Fatalf("Authorization = %q, want Bearer token-1", got)
		}
		return &http.Response{StatusCode: http.StatusOK, Body: io.NopCloser(bytes.NewReader(nil)), Header: make(http.Header)}, nil
	})

	if err := client.DeleteConversation(context.Background(), "token-1", "s:user-1:user-2"); err != nil {
		t.Fatalf("DeleteConversation() error = %v", err)
	}
}

func TestClientPullMessages(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		if r.Method != http.MethodPost || r.URL.Path != "/api/im/conversations/sync/pull" {
			t.Fatalf("unexpected request %s %s", r.Method, r.URL.Path)
		}
		var body map[string]any
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Fatalf("Decode() error = %v", err)
		}
		if int(body["limitPerConversation"].(float64)) != 50 {
			t.Fatalf("unexpected body = %#v", body)
		}
		ranges := body["ranges"].([]any)
		if len(ranges) != 1 {
			t.Fatalf("ranges = %#v", ranges)
		}
		return jsonResponse(map[string]any{
			"conversations": []map[string]any{{
				"conversationId": "s:user-1:user-2",
				"endSeq":         int64(11),
				"completed":      true,
				"messages": []map[string]any{{
					"seq":            int64(11),
					"serverMsgId":    "server-1",
					"senderId":       "user-1",
					"senderNickName": "Alice",
					"receiverId":     "user-2",
					"contentType":    int32(101),
					"sessionType":    int32(1),
					"content":        "aGVsbG8=",
					"sendTime":       int64(456),
				}},
			}},
		}), nil
	})
	items, err := client.PullMessages(context.Background(), "token-1", []types.SeqRange{{
		ConversationID: "s:user-1:user-2",
		BeginSeq:       1,
		EndSeq:         11,
	}}, 50)
	if err != nil {
		t.Fatalf("PullMessages() error = %v", err)
	}
	if len(items) != 1 || len(items[0].Messages) != 1 || string(items[0].Messages[0].Content) != "hello" {
		t.Fatalf("unexpected pull messages = %#v", items)
	}
}

func TestClientAckReadSeq(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		if r.Method != http.MethodPut || r.URL.Path != "/api/im/conversations/s:user-1:user-2/read-seq" {
			t.Fatalf("unexpected request %s %s", r.Method, r.URL.Path)
		}
		var body map[string]any
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Fatalf("Decode() error = %v", err)
		}
		if int64(body["readSeq"].(float64)) != 12 {
			t.Fatalf("unexpected body = %#v", body)
		}
		return &http.Response{StatusCode: http.StatusOK, Body: io.NopCloser(bytes.NewReader(nil)), Header: make(http.Header)}, nil
	})
	if err := client.AckReadSeq(context.Background(), "token-1", "s:user-1:user-2", 12); err != nil {
		t.Fatalf("AckReadSeq() error = %v", err)
	}
}

func TestClientAddFriend(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		if r.Method != http.MethodPost {
			t.Fatalf("method = %q, want POST", r.Method)
		}
		if r.URL.Path != "/api/im/friends/requests" {
			t.Fatalf("path = %q", r.URL.Path)
		}
		var body map[string]string
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Fatalf("Decode() error = %v", err)
		}
		if body["friendUserId"] != "user-2" || body["requestMessage"] != "hi" {
			t.Fatalf("unexpected body = %#v", body)
		}
		return &http.Response{StatusCode: http.StatusOK, Body: io.NopCloser(bytes.NewReader(nil)), Header: make(http.Header)}, nil
	})
	if err := client.AddFriend(context.Background(), "token-1", "user-2", "hi"); err != nil {
		t.Fatalf("AddFriend() error = %v", err)
	}
}

func TestClientListsAndHandlesFriendRequests(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		switch r.URL.Path {
		case "/api/im/friends/requests/incoming":
			if r.Method != http.MethodGet {
				t.Fatalf("method = %q, want GET", r.Method)
			}
			return jsonResponse([]map[string]any{{
				"fromUserId": "user-2", "toUserId": "user-1", "reqMsg": "hello",
				"handleResult": 0, "createTime": int64(123),
			}}), nil
		case "/api/im/friends/requests/accept", "/api/im/friends/requests/reject", "/api/im/friends/requests/cancel":
			if r.Method != http.MethodPost {
				t.Fatalf("method = %q, want POST", r.Method)
			}
			var body map[string]string
			if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
				t.Fatalf("Decode() error = %v", err)
			}
			if body["friendUserId"] != "user-2" {
				t.Fatalf("body = %#v", body)
			}
			return jsonResponse(map[string]any{}), nil
		default:
			t.Fatalf("unexpected path = %q", r.URL.Path)
			return nil, nil
		}
	})

	requests, err := client.ListIncomingFriendRequests(context.Background(), "token-1")
	if err != nil || len(requests) != 1 || requests[0].FromUserID != "user-2" || requests[0].Status != types.FriendRequestPending {
		t.Fatalf("requests = %#v, err = %v", requests, err)
	}
	for name, call := range map[string]func() error{
		"accept": func() error { return client.AcceptFriendRequest(context.Background(), "token-1", "user-2") },
		"reject": func() error { return client.RejectFriendRequest(context.Background(), "token-1", "user-2") },
		"cancel": func() error { return client.CancelFriendRequest(context.Background(), "token-1", "user-2") },
	} {
		if err := call(); err != nil {
			t.Fatalf("%s error = %v", name, err)
		}
	}
}

func TestClientPullMessagesOrdersBodyRanges(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		var body struct {
			Ranges []struct {
				ConversationID string `json:"conversationId"`
			} `json:"ranges"`
		}
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Fatalf("Decode() error = %v", err)
		}
		got := []string{body.Ranges[0].ConversationID, body.Ranges[1].ConversationID}
		sort.Strings(got)
		if got[0] != "g:group-1" || got[1] != "s:user-1:user-2" {
			t.Fatalf("unexpected ranges = %#v", got)
		}
		return jsonResponse(map[string]any{"conversations": []any{}}), nil
	})
	_, err := client.PullMessages(context.Background(), "token-1", []types.SeqRange{
		{ConversationID: "g:group-1", BeginSeq: 1, EndSeq: 2},
		{ConversationID: "s:user-1:user-2", BeginSeq: 3, EndSeq: 4},
	}, 20)
	if err != nil {
		t.Fatalf("PullMessages() error = %v", err)
	}
}

func TestClientSyncConversationMutationsAndSendStatusAndPeerReadSeq(t *testing.T) {
	client := New("https://example.invalid", time.Second)
	client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		switch r.URL.Path {
		case "/api/im/conversations/s:u1:u2/mutations":
			if r.Method != http.MethodGet {
				t.Fatalf("method = %q, want GET", r.Method)
			}
			if got := r.URL.Query().Get("afterCreatedAt"); got != "100" {
				t.Fatalf("afterCreatedAt = %q, want 100", got)
			}
			if got := r.URL.Query().Get("afterMutationId"); got != "m-1" {
				t.Fatalf("afterMutationId = %q, want m-1", got)
			}
			if got := r.URL.Query().Get("limit"); got != "50" {
				t.Fatalf("limit = %q, want 50", got)
			}
			return jsonResponse(map[string]any{
				"mutations": []map[string]any{{
					"mutationId":      "m-2",
					"conversationId":  "s:u1:u2",
					"serverMsgId":     "srv-10",
					"operatorUserId":  "u2",
					"operatorName":    "Bob",
					"revokedAt":       int64(200),
					"mutationVersion": int64(2),
				}},
				"nextCreatedAt":  int64(200),
				"nextMutationId": "m-2",
				"hasMore":        true,
			}), nil
		case "/api/im/conversations/s:u1:u2/send-status":
			if r.Method != http.MethodPost {
				t.Fatalf("method = %q, want POST", r.Method)
			}
			var body struct {
				ClientMsgIDs []string `json:"clientMsgIds"`
			}
			if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
				t.Fatalf("decode body error = %v", err)
			}
			if len(body.ClientMsgIDs) != 2 || body.ClientMsgIDs[0] != "c1" || body.ClientMsgIDs[1] != "c2" {
				t.Fatalf("unexpected clientMsgIds = %#v", body.ClientMsgIDs)
			}
			return jsonResponse(map[string]any{
				"conversationId": "s:u1:u2",
				"items": []map[string]any{
					{"clientMsgId": "c1", "status": "COMMITTED", "serverMsgId": "srv-1", "seq": int64(42)},
					{"clientMsgId": "c2", "status": "REJECTED", "errorCode": 2001, "rejectedAt": int64(300)},
				},
			}), nil
		case "/api/im/conversations/read-snapshots":
			return jsonResponse([]map[string]any{
				{"conversationId": "s:u1:u2", "readSeq": 5, "maxSeq": 10, "unreadCount": 0, "peerDeliveredSeq": 9, "peerReadSeq": 8},
			}), nil
		default:
			t.Fatalf("unexpected path = %q", r.URL.Path)
			return nil, nil
		}
	})

	mutRes, err := client.SyncConversationMutations(context.Background(), "token-1", "s:u1:u2", types.MessageMutationSyncCursor{
		AfterCreatedAt:  100,
		AfterMutationID: "m-1",
	}, 50)
	if err != nil {
		t.Fatalf("SyncConversationMutations() error = %v", err)
	}
	if !mutRes.HasMore || mutRes.NextCreatedAt != 200 || mutRes.NextMutationID != "m-2" || len(mutRes.Mutations) != 1 || mutRes.Mutations[0].ServerMsgID != "srv-10" {
		t.Fatalf("unexpected mutation response = %+v", mutRes)
	}

	statusRes, err := client.CheckPendingSendStatus(context.Background(), "token-1", "s:u1:u2", []string{"c1", "c2"})
	if err != nil {
		t.Fatalf("CheckPendingSendStatus() error = %v", err)
	}
	if len(statusRes.Items) != 2 || statusRes.Items[0].Status != types.PendingSendStatusCommitted || statusRes.Items[0].Seq != 42 || statusRes.Items[1].Status != types.PendingSendStatusRejected || statusRes.Items[1].ErrorCode != 2001 {
		t.Fatalf("unexpected send status response = %+v", statusRes)
	}

	snaps, err := client.GetConversationReadSnapshots(context.Background(), "token-1")
	if err != nil {
		t.Fatalf("GetConversationReadSnapshots() error = %v", err)
	}
	if len(snaps) != 1 || snaps[0].PeerReadSeq != 8 || snaps[0].PeerDeliveredSeq != 9 {
		t.Fatalf("unexpected snapshots = %+v", snaps)
	}
}

type roundTripFunc func(*http.Request) (*http.Response, error)

func (fn roundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) {
	return fn(r)
}

func jsonResponse(body any) *http.Response {
	payload, err := json.Marshal(body)
	if err != nil {
		panic(err)
	}
	return &http.Response{
		StatusCode: http.StatusOK,
		Body:       io.NopCloser(bytes.NewReader(payload)),
		Header:     make(http.Header),
	}
}

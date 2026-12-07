package devauth

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestS2SClientQuickDevLoginAndGroupOps(t *testing.T) {
	var seenPaths []string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if got := r.Header.Get("X-IM-Server-Secret"); got != "s2s-secret" {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		seenPaths = append(seenPaths, r.URL.Path)
		switch r.URL.Path {
		case "/api/server/users/sync":
			w.WriteHeader(http.StatusOK)
		case "/api/server/tokens":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"token":    "im-token-123",
				"expireAt": 999999,
			})
		case "/api/server/groups":
			_ = json.NewEncoder(w).Encode(CreatedGroup{
				GroupID:     "g-100",
				GroupName:   "Core",
				MemberCount: 2,
			})
		case "/api/server/groups/g-100/members", "/api/server/groups/g-100/members/remove", "/api/server/groups/g-100/dismiss":
			w.WriteHeader(http.StatusOK)
		default:
			http.NotFound(w, r)
		}
	}))
	defer server.Close()

	client := NewS2SClient(server.Client())
	res, err := client.QuickDevLogin(context.Background(), server.URL, "s2s-secret", "alice", "", "box-1", "cli")
	if err != nil {
		t.Fatalf("QuickDevLogin error = %v", err)
	}
	if res.Token != "im-token-123" || res.UserID != "alice" || res.Nickname != "alice" {
		t.Fatalf("unexpected login result: %+v", res)
	}

	grp, err := client.CreateGroup(context.Background(), server.URL, "s2s-secret", "alice", "Core", []string{"bob"})
	if err != nil {
		t.Fatalf("CreateGroup error = %v", err)
	}
	if grp.GroupID != "g-100" {
		t.Fatalf("GroupID = %q, want g-100", grp.GroupID)
	}
	if err := client.AddGroupMembers(context.Background(), server.URL, "s2s-secret", "g-100", []string{"carol"}); err != nil {
		t.Fatalf("AddGroupMembers error = %v", err)
	}
	if err := client.RemoveGroupMembers(context.Background(), server.URL, "s2s-secret", "g-100", []string{"carol"}); err != nil {
		t.Fatalf("RemoveGroupMembers error = %v", err)
	}
	if err := client.DismissGroup(context.Background(), server.URL, "s2s-secret", "g-100"); err != nil {
		t.Fatalf("DismissGroup error = %v", err)
	}
	if len(seenPaths) != 6 {
		t.Fatalf("seenPaths = %v, want 6 calls", seenPaths)
	}
}

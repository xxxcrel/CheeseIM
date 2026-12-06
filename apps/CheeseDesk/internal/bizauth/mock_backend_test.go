package bizauth

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestMockBackendLoginWithPhone(t *testing.T) {
	var syncedUser string
	var tokenIssued int

	fakeIM := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if got := r.Header.Get("X-IM-Server-Secret"); got != "secret-123" {
			t.Fatalf("unexpected secret = %q", got)
		}
		switch r.URL.Path {
		case "/api/server/users/sync":
			var users []struct {
				UserID string `json:"userId"`
			}
			_ = json.NewDecoder(r.Body).Decode(&users)
			if len(users) == 1 {
				syncedUser = users[0].UserID
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"synced": 1})
		case "/api/server/tokens":
			tokenIssued++
			_ = json.NewEncoder(w).Encode(map[string]any{"token": "jwt-ok", "expireAt": int64(1999999999000)})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer fakeIM.Close()

	mock := NewMockBackend(fakeIM.Client())

	if _, err := mock.LoginWithPhone(context.Background(), fakeIM.URL, "secret-123", "13800138001", "000000", "desk-1", "macos"); err == nil {
		t.Fatal("expected password mismatch error")
	}

	res, err := mock.LoginWithPhone(context.Background(), fakeIM.URL, "secret-123", "13800138001", "138001", "desk-1", "macos")
	if err != nil {
		t.Fatalf("LoginWithPhone() error = %v", err)
	}
	if res.UserID != "13800138001" || res.Nickname != "用户8001" || res.IMToken != "jwt-ok" {
		t.Fatalf("unexpected result = %+v", res)
	}
	if syncedUser != "13800138001" || tokenIssued != 1 {
		t.Fatalf("synced=%q issued=%d", syncedUser, tokenIssued)
	}
}

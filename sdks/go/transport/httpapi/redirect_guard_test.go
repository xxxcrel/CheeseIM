package httpapi

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
	"time"
)

func TestCheckRedirectBlocksDowngradeAndDisallowedHost(t *testing.T) {
	cli := New("https://api.example.com", 2*time.Second)

	// 1. HTTPS -> HTTP 降级被拒绝并清理 Authorization。
	origURL, _ := url.Parse("https://api.example.com/api/im/media/1/download")
	downgradeURL, _ := url.Parse("http://api.example.com/file")
	req := &http.Request{
		URL:    downgradeURL,
		Header: http.Header{"Authorization": []string{"Bearer secret"}},
	}
	err := cli.checkRedirect(req, []*http.Request{{URL: origURL}})
	if !errors.Is(err, ErrInsecureRedirect) {
		t.Fatalf("expected ErrInsecureRedirect, got %v", err)
	}
	if req.Header.Get("Authorization") != "" {
		t.Fatalf("expected Authorization stripped on downgrade redirect")
	}

	// 2. 跨主机重定向到未允许域名被拒绝并清理 Authorization。
	evilURL, _ := url.Parse("https://evil.example.net/file")
	req2 := &http.Request{
		URL:    evilURL,
		Header: http.Header{"Authorization": []string{"Bearer secret"}},
	}
	err = cli.checkRedirect(req2, []*http.Request{{URL: origURL}})
	if !errors.Is(err, ErrDisallowedRedirectHost) {
		t.Fatalf("expected ErrDisallowedRedirectHost, got %v", err)
	}
	if req2.Header.Get("Authorization") != "" {
		t.Fatalf("expected Authorization stripped on disallowed cross-host redirect")
	}

	// 3. 跨主机重定向到已允许域名放行，但仍不透传 Authorization。
	cli.SetAllowedRedirectHosts("cdn.example.com")
	cdnURL, _ := url.Parse("https://cdn.example.com/blob")
	req3 := &http.Request{
		URL:    cdnURL,
		Header: http.Header{"Authorization": []string{"Bearer secret"}},
	}
	if err := cli.checkRedirect(req3, []*http.Request{{URL: origURL}}); err != nil {
		t.Fatalf("expected allowed redirect host to pass, got %v", err)
	}
	if req3.Header.Get("Authorization") != "" {
		t.Fatalf("expected Authorization NOT forwarded across hosts")
	}
}

func TestClientCrossHostRedirectWithAllowedHostStripsAuthEndToEnd(t *testing.T) {
	var cdnGotAuth string
	cdn := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		cdnGotAuth = r.Header.Get("Authorization")
		w.WriteHeader(http.StatusOK)
	}))
	defer cdn.Close()

	cdnParsed, _ := url.Parse(cdn.URL)
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, cdn.URL+"/object", http.StatusFound)
	}))
	defer api.Close()

	cli := New(api.URL, 2*time.Second)
	cli.SetAllowedRedirectHosts(cdnParsed.Host)
	if err := cli.doJSON(context.Background(), http.MethodGet, "/start", "tok-1", nil, nil); err != nil {
		t.Fatalf("doJSON() error = %v", err)
	}
	if cdnGotAuth != "" {
		t.Fatalf("expected empty Authorization on CDN host, got %q", cdnGotAuth)
	}
}

func TestClientGetConversationMaxSeqsPage(t *testing.T) {
	cli := New("https://example.invalid", time.Second)
	cli.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		if r.Method != http.MethodGet || r.URL.Path != "/api/im/conversations/max-seqs/page" {
			t.Fatalf("unexpected request %s %s", r.Method, r.URL.Path)
		}
		q := r.URL.Query()
		if got := q["conversationIds"]; len(got) != 2 || got[0] != "s:u1:u2" || got[1] != "g:g1" {
			t.Fatalf("conversationIds = %v", got)
		}
		if q.Get("cursor") != "cur-1" || q.Get("limit") != "50" {
			t.Fatalf("unexpected query = %s", r.URL.RawQuery)
		}
		return jsonResponse(map[string]any{
			"items": []map[string]any{
				{"conversationId": "s:u1:u2", "maxSeq": int64(15)},
				{"conversationId": "g:g1", "maxSeq": int64(99)},
			},
			"nextCursor": "cur-2",
			"hasMore":    true,
		}), nil
	})
	page, err := cli.GetConversationMaxSeqsPage(context.Background(), "tok-1", []string{"s:u1:u2", "g:g1"}, "cur-1", 50)
	if err != nil {
		t.Fatalf("GetConversationMaxSeqsPage() error = %v", err)
	}
	if !page.HasMore || page.NextCursor != "cur-2" || len(page.Items) != 2 || page.Items[1].MaxSeq != 99 {
		t.Fatalf("unexpected page = %+v", page)
	}
}

package protocol

import (
	"strings"
	"testing"
)

func TestFormatAndParseRoundTrip(t *testing.T) {
	ev := CIEvent{
		Source:   SourceGitHubActions,
		Project:  "github.com/team/order",
		Pipeline: "build-81",
		Status:   StatusFailed,
		RunID:    "run-81",
		Version:  4,
		Branch:   "main",
		Rev:      "0123456789abcdef0123456789abcdef01234567",
		Duration: "2m14s",
		URL:      "https://github.com/team/order/actions/runs/81",
		Summary:  "Unit tests failed in RetryHandlerTest\nLine 2 detail",
	}

	encoded, err := FormatCIEvent(ev)
	if err != nil {
		t.Fatalf("FormatCIEvent failed: %v", err)
	}

	wantPrefix := "[CheeseIM CI v1] github-actions · github.com/team/order · build-81 · failed\n"
	if !strings.HasPrefix(encoded, wantPrefix) {
		t.Fatalf("unexpected header, got:\n%s", encoded)
	}
	if !strings.HasSuffix(encoded, "\n[End CheeseIM CI]") {
		t.Fatalf("missing footer, got:\n%s", encoded)
	}

	got, err := ParseCIEvent(encoded)
	if err != nil {
		t.Fatalf("ParseCIEvent failed: %v", err)
	}
	if got != ev {
		t.Fatalf("round-trip mismatch:\ngot:  %+v\nwant: %+v", got, ev)
	}
}

func TestDeterministicClientMsgID(t *testing.T) {
	a := CIEvent{
		Source:   SourceGitHubActions,
		Project:  "github.com/team/order",
		Pipeline: "build-81",
		Status:   StatusFailed,
		RunID:    "run-81",
		Version:  4,
		Summary:  "first summary",
	}
	b := a
	b.Summary = "different summary"

	idA := DeterministicClientMsgID(a)
	idB := DeterministicClientMsgID(b)
	if !strings.HasPrefix(idA, "ci:") || len(idA) != 16 {
		t.Fatalf("unexpected clientMsgId format: %q", idA)
	}
	if idA != idB {
		t.Fatalf("expected identical clientMsgId, got %q vs %q", idA, idB)
	}

	c := a
	c.Version = 5
	c.Status = StatusRecovered
	if DeterministicClientMsgID(c) == idA {
		t.Fatalf("expected distinct clientMsgId for recovered v5")
	}
}

func TestValidationRejections(t *testing.T) {
	base := CIEvent{
		Source:   SourceGitHubActions,
		Project:  "github.com/team/order",
		Pipeline: "build",
		Status:   StatusFailed,
		RunID:    "run-1",
	}

	cases := []struct {
		name string
		edit func(*CIEvent)
	}{
		{"invalid source", func(e *CIEvent) { e.Source = "unknown" }},
		{"invalid status", func(e *CIEvent) { e.Status = "broken" }},
		{"header delimiter in pipeline", func(e *CIEvent) { e.Pipeline = "a · b" }},
		{"missing run", func(e *CIEvent) { e.RunID = "" }},
		{"negative version", func(e *CIEvent) { e.Version = -1 }},
		{"invalid rev", func(e *CIEvent) { e.Rev = "abc123" }},
		{"http url", func(e *CIEvent) { e.URL = "http://github.com/team/order/actions/runs/1" }},
		{"userinfo url", func(e *CIEvent) { e.URL = "https://user:pass@github.com/team/order" }},
		{"control char url", func(e *CIEvent) { e.URL = "https://github.com/team/order\x00" }},
		{"end marker in summary", func(e *CIEvent) { e.Summary = "ok\n[End CheeseIM CI]\nfake" }},
		{"oversized summary", func(e *CIEvent) { e.Summary = strings.Repeat("x", MaxPayloadBytes) }},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			ev := base
			tc.edit(&ev)
			if _, err := FormatCIEvent(ev); err == nil {
				t.Fatalf("expected error for %s", tc.name)
			}
		})
	}
}

func TestValidateURLTrustedDomains(t *testing.T) {
	if err := ValidateURL("https://github.com/team/order/actions/runs/1", []string{"github.com"}); err != nil {
		t.Fatalf("expected valid domain: %v", err)
	}
	if err := ValidateURL("https://evil.example/team/order/actions/runs/1", []string{"github.com"}); err == nil {
		t.Fatalf("expected untrusted domain error")
	}
	if err := ValidateURL("https://ci.gitlab.internal/team/order/-/pipelines/9", []string{"gitlab.internal"}); err != nil {
		t.Fatalf("expected subdomain match: %v", err)
	}
}

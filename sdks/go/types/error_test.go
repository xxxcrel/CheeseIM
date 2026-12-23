package types

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"testing"
)

func TestGeneratedErrorCatalogMatchesContract(t *testing.T) {
	catalogPath := filepath.Join("..", "..", "..", "contracts", "errors", "error-codes.json")
	raw, err := os.ReadFile(catalogPath)
	if err != nil {
		t.Fatalf("read error catalog: %v", err)
	}
	var expected []struct {
		Code   int    `json:"code"`
		Name   string `json:"name"`
		Action string `json:"action"`
	}
	if err := json.Unmarshal(raw, &expected); err != nil {
		t.Fatalf("unmarshal error catalog: %v", err)
	}

	actual := AllErrorSpecs()
	if len(actual) != len(expected) {
		t.Fatalf("AllErrorSpecs() len = %d, want %d", len(actual), len(expected))
	}
	for i, exp := range expected {
		got := actual[i]
		if got.Code != exp.Code || got.Name != exp.Name || string(got.Action) != exp.Action {
			t.Fatalf("entry[%d] = %+v, want %+v", i, got, exp)
		}
		spec, ok := LookupErrorSpec(exp.Code)
		if !ok || spec != got {
			t.Fatalf("LookupErrorSpec(%d) = (%+v, %v), want (%+v, true)", exp.Code, spec, ok, got)
		}
		if ErrorActionOf(exp.Code) != ErrorAction(exp.Action) {
			t.Fatalf("ErrorActionOf(%d) = %q, want %q", exp.Code, ErrorActionOf(exp.Code), exp.Action)
		}
		if ErrorNameOf(exp.Code) != exp.Name {
			t.Fatalf("ErrorNameOf(%d) = %q, want %q", exp.Code, ErrorNameOf(exp.Code), exp.Name)
		}
	}
}

func TestIMErrorSupportsErrorsAsIsAndUnknownCode(t *testing.T) {
	sentinel := errors.New("sentinel failure")
	imErr := NewIMError(ErrorCodeMessageRevokeWindowExpired, "expired", "req-1501", 409)
	imErr.Err = sentinel

	wrapped := fmt.Errorf("outer context: %w", imErr)
	var extracted *IMError
	if !errors.As(wrapped, &extracted) {
		t.Fatal("errors.As(wrapped, &extracted) = false, want true")
	}
	if extracted.Code != 1501 || extracted.Name != "MESSAGE_REVOKE_WINDOW_EXPIRED" ||
		extracted.Action != ErrorActionReject || extracted.RequestID != "req-1501" || extracted.HTTPStatus != 409 {
		t.Fatalf("extracted = %+v", extracted)
	}
	if !errors.Is(wrapped, sentinel) {
		t.Fatal("errors.Is(wrapped, sentinel) = false, want true")
	}

	unknown := NewIMError(9999, "future error", "req-9999", 502)
	if unknown.Code != 9999 || unknown.Name != "" || unknown.Action != ErrorActionUnknown || unknown.RequestID != "req-9999" || unknown.HTTPStatus != 502 {
		t.Fatalf("unknown = %+v", unknown)
	}
}

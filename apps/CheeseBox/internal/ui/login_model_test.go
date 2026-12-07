package ui

import (
	"strings"
	"testing"

	tea "github.com/charmbracelet/bubbletea"
)

func TestLoginModelDefaultsAndSubmit(t *testing.T) {
	model := NewLoginModel()

	values := model.Values()
	if values[0] != "" || values[1] != "" {
		t.Fatalf("unexpected values = %#v", values)
	}
	if model.Mode() != LoginModeToken {
		t.Fatalf("mode = %v, want LoginModeToken", model.Mode())
	}

	_, cmd := model.Update(tea.KeyMsg{Type: tea.KeyEnter})
	msg := cmd()
	if _, ok := msg.(LoginSubmittedMsg); !ok {
		t.Fatalf("msg = %#v, want LoginSubmittedMsg", msg)
	}
}

func TestLoginModelTabCyclesFocusAndModeToggle(t *testing.T) {
	model := NewLoginModel()
	updated, _ := model.Update(tea.KeyMsg{Type: tea.KeyTab})
	model = updated.(LoginModel)
	if model.Focus() != 1 {
		t.Fatalf("focus = %d, want 1", model.Focus())
	}

	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyF2})
	model = updated.(LoginModel)
	if model.Mode() != LoginModeQuickDev {
		t.Fatalf("mode = %v, want LoginModeQuickDev", model.Mode())
	}
}

func TestLoginModelViewContainsBrandModeAndError(t *testing.T) {
	model := NewLoginModel()
	model.SetError("invalid token")
	view := model.View()
	if !strings.Contains(view, "CheeseBox") || !strings.Contains(view, "IM Token") || !strings.Contains(view, "Quick Dev") {
		t.Fatalf("view = %q", view)
	}
	if !strings.Contains(view, "invalid token") {
		t.Fatalf("expected inline error in view, got %q", view)
	}
	if strings.Contains(strings.ToLower(view), "assertion") {
		t.Fatalf("stale assertion terminology found in login view: %q", view)
	}
}

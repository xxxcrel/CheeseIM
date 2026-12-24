package config

import (
	"testing"

	"github.com/cheeseim/cheesedesk/internal/appicon"
)

func TestPreferencesAppIconDefaultNormalizeAndRoundTrip(t *testing.T) {
	dir := t.TempDir()

	initial := LoadPreferences(dir)
	if initial.AppIcon != appicon.DefaultID {
		t.Fatalf("expected default appIcon %q, got %q", appicon.DefaultID, initial.AppIcon)
	}

	initial.AppIcon = "espresso"
	saved, err := SavePreferences(dir, initial)
	if err != nil {
		t.Fatalf("SavePreferences failed: %v", err)
	}
	if saved.AppIcon != "espresso" {
		t.Fatalf("expected saved appIcon espresso, got %q", saved.AppIcon)
	}

	reloaded := LoadPreferences(dir)
	if reloaded.AppIcon != "espresso" {
		t.Fatalf("expected reloaded appIcon espresso, got %q", reloaded.AppIcon)
	}

	reloaded.AppIcon = "invalid-icon-id"
	normalized := reloaded.Normalize()
	if normalized.AppIcon != appicon.DefaultID {
		t.Fatalf("expected invalid appIcon to fallback to %q, got %q", appicon.DefaultID, normalized.AppIcon)
	}
}

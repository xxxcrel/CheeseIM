package appicon

import (
	"bytes"
	"image"
	"image/png"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestCatalogAndEmbeddedPNGs(t *testing.T) {
	presets := List()
	if len(presets) != 8 {
		t.Fatalf("expected 8 presets, got %d", len(presets))
	}
	if !IsValid(DefaultID) {
		t.Fatalf("default icon %q must be valid", DefaultID)
	}
	if Normalize("unknown-icon") != DefaultID {
		t.Fatalf("unknown icon must normalize to %q", DefaultID)
	}

	seen := make(map[string]bool, len(presets))
	for _, p := range presets {
		if seen[p.ID] {
			t.Fatalf("duplicate preset id %q", p.ID)
		}
		seen[p.ID] = true

		img, err := png.Decode(bytes.NewReader(PNG(p.ID)))
		if err != nil {
			t.Fatalf("preset %q png decode failed: %v", p.ID, err)
		}
		if img.Bounds().Dx() != 256 || img.Bounds().Dy() != 256 {
			t.Fatalf("preset %q expected 256x256, got %dx%d", p.ID, img.Bounds().Dx(), img.Bounds().Dy())
		}

		trayImg, err := png.Decode(bytes.NewReader(TrayPNG(p.ID)))
		if err != nil {
			t.Fatalf("preset %q tray png decode failed: %v", p.ID, err)
		}
		if trayImg.Bounds().Dx() != 64 || trayImg.Bounds().Dy() != 64 {
			t.Fatalf("preset %q expected 64x64 tray, got %dx%d", p.ID, trayImg.Bounds().Dx(), trayImg.Bounds().Dy())
		}
	}
}

func TestDockIconPlateSize(t *testing.T) {
	for _, preset := range List() {
		icon, err := png.Decode(bytes.NewReader(DockPNG(preset.ID)))
		if err != nil {
			t.Fatal(err)
		}
		var plate image.Rectangle
		canvas := icon.Bounds()
		for y := range canvas.Dy() {
			for x := range canvas.Dx() {
				if _, _, _, alpha := icon.At(x, y).RGBA(); alpha >= 0xf000 {
					plate = plate.Union(image.Rect(x, y, x+1, y+1))
				}
			}
		}
		for _, inset := range []int{plate.Min.X, plate.Min.Y, canvas.Max.X - plate.Max.X, canvas.Max.Y - plate.Max.Y} {
			percent := 100 * inset / canvas.Dx()
			if percent < 9 || percent > 10 {
				t.Fatalf("%s: visible Dock plate %v in canvas %v", preset.ID, plate, canvas)
			}
		}
	}
}

func TestHandlerServesPresetsAndRejectsUnknown(t *testing.T) {
	h := http.StripPrefix("/app-icons/", Handler())

	rec := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodGet, "/app-icons/espresso.png", nil)
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 for espresso.png, got %d", rec.Code)
	}
	if ct := rec.Header().Get("Content-Type"); ct != "image/png" {
		t.Fatalf("expected image/png, got %q", ct)
	}
	if !bytes.Equal(rec.Body.Bytes(), PNG("espresso")) {
		t.Fatalf("served bytes mismatch espresso preset")
	}

	rec404 := httptest.NewRecorder()
	req404 := httptest.NewRequest(http.MethodGet, "/app-icons/nonexistent.png", nil)
	h.ServeHTTP(rec404, req404)
	if rec404.Code != http.StatusNotFound {
		t.Fatalf("expected 404 for unknown icon, got %d", rec404.Code)
	}
}

package devauth

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

func TestGenerateIMToken(t *testing.T) {
	secret := "local-integration-secret-at-least-32-bytes"
	token, err := GenerateIMToken("user-1", "dev-1", 8, secret, "jti-1", time.Unix(100, 0), time.Hour)
	if err != nil {
		t.Fatalf("GenerateIMToken() error = %v", err)
	}
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		t.Fatalf("token parts = %d", len(parts))
	}
	mac := hmac.New(sha256.New, []byte(secret))
	_, _ = mac.Write([]byte(parts[0] + "." + parts[1]))
	want := base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
	if !hmac.Equal([]byte(parts[2]), []byte(want)) {
		t.Fatal("signature mismatch")
	}
	rawClaims, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		t.Fatalf("decode claims: %v", err)
	}
	var claims map[string]any
	if err := json.Unmarshal(rawClaims, &claims); err != nil {
		t.Fatalf("unmarshal claims: %v", err)
	}
	if claims["sub"] != "user-1" || claims["did"] != "dev-1" || claims["iss"] != "cheeseim" || int(claims["pid"].(float64)) != 8 {
		t.Fatalf("unexpected claims = %#v", claims)
	}
}

func TestGenerateIMTokenRejectsWeakSecret(t *testing.T) {
	if _, err := GenerateIMToken("user-1", "dev-1", 8, "weak", "jti", time.Now(), time.Hour); err == nil {
		t.Fatal("GenerateIMToken() error = nil")
	}
}

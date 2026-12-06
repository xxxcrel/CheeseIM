package devauth

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"time"
)

// GenerateIMToken 仅为本地联调签发 HS256 IM Token（claims: sub/did/pid/jti/iss/iat/exp）。
// 生产环境不得在桌面客户端内嵌签发密钥，必须由业务后端签发。
func GenerateIMToken(userID, deviceID string, platformID int, secret, jwtID string, now time.Time, lifetime time.Duration) (string, error) {
	if userID == "" || deviceID == "" || jwtID == "" {
		return "", fmt.Errorf("user, device and jti are required")
	}
	if len([]byte(secret)) < 32 {
		return "", fmt.Errorf("secret must contain at least 32 bytes")
	}
	if lifetime <= 0 {
		return "", fmt.Errorf("lifetime must be positive")
	}
	header, _ := json.Marshal(map[string]string{"alg": "HS256", "typ": "JWT"})
	claims, _ := json.Marshal(map[string]any{
		"sub": userID,
		"did": deviceID,
		"pid": platformID,
		"iss": "cheeseim",
		"jti": jwtID,
		"iat": now.Unix(),
		"exp": now.Add(lifetime).Unix(),
	})
	unsigned := encodeSegment(header) + "." + encodeSegment(claims)
	mac := hmac.New(sha256.New, []byte(secret))
	_, _ = mac.Write([]byte(unsigned))
	return unsigned + "." + encodeSegment(mac.Sum(nil)), nil
}

func encodeSegment(value []byte) string {
	return base64.RawURLEncoding.EncodeToString(value)
}

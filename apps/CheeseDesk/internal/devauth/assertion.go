package devauth

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"time"
)

// GenerateAssertion 仅为本地联调模拟外部账户域签发一次性 HS256 登录断言。
// 该能力不属于 IM SDK，生产环境不得在桌面客户端内嵌签发密钥。
func GenerateAssertion(userID, issuer, audience, secret, jwtID string, now time.Time, lifetime time.Duration) (string, error) {
	if userID == "" || issuer == "" || audience == "" || jwtID == "" {
		return "", fmt.Errorf("user, issuer, audience and jti are required")
	}
	if len([]byte(secret)) < 32 {
		return "", fmt.Errorf("secret must contain at least 32 bytes")
	}
	if lifetime <= 0 || lifetime > time.Minute {
		return "", fmt.Errorf("lifetime must be within (0, 1m]")
	}
	header, _ := json.Marshal(map[string]string{"alg": "HS256", "typ": "JWT"})
	claims, _ := json.Marshal(map[string]any{
		"sub": userID, "iss": issuer, "aud": audience, "jti": jwtID,
		"iat": now.Unix(), "exp": now.Add(lifetime).Unix(),
	})
	unsigned := encodeSegment(header) + "." + encodeSegment(claims)
	mac := hmac.New(sha256.New, []byte(secret))
	_, _ = mac.Write([]byte(unsigned))
	return unsigned + "." + encodeSegment(mac.Sum(nil)), nil
}

func encodeSegment(value []byte) string {
	return base64.RawURLEncoding.EncodeToString(value)
}

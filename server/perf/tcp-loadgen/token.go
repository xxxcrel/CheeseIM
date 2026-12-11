package main

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"time"
)

// TokenConfig 对应服务端 ImTokenService 的 HS256 签发契约。
type TokenConfig struct {
	Secret     string
	Issuer     string
	TTLSeconds int64
}

type jwtHeader struct {
	Alg string `json:"alg"`
	Typ string `json:"typ"`
	Kid string `json:"kid"`
}

type jwtClaims struct {
	Sub   string `json:"sub"`
	Jti   string `json:"jti"`
	Did   string `json:"did"`
	Pid   int    `json:"pid"`
	IatMs int64  `json:"iat_ms"`
	Iat   int64  `json:"iat"`
	Exp   int64  `json:"exp"`
	Iss   string `json:"iss,omitempty"`
}

var jwtHeaderEncoded = func() string {
	raw, _ := json.Marshal(jwtHeader{
		Alg: "HS256",
		Typ: "JWT",
		Kid: "current",
	})
	return base64.RawURLEncoding.EncodeToString(raw)
}()

// IssueIMToken 本地签发与服务端 ImTokenService 完全兼容的 HS256 IM Token。
func IssueIMToken(cfg TokenConfig, userID, deviceID string, platformID int, jti string, now time.Time) (string, error) {
	if len(cfg.Secret) < 32 {
		return "", errors.New("token secret must be at least 32 bytes")
	}
	if userID == "" || deviceID == "" {
		return "", errors.New("userID and deviceID must not be empty")
	}
	ttl := cfg.TTLSeconds
	if ttl <= 0 {
		ttl = 3600
	}
	nowMs := now.UnixMilli()
	iatSec := now.Unix()
	expSec := iatSec + ttl

	claims := jwtClaims{
		Sub:   userID,
		Jti:   jti,
		Did:   deviceID,
		Pid:   platformID,
		IatMs: nowMs,
		Iat:   iatSec,
		Exp:   expSec,
		Iss:   cfg.Issuer,
	}
	payloadRaw, err := json.Marshal(claims)
	if err != nil {
		return "", fmt.Errorf("marshal jwt claims: %w", err)
	}
	payloadEncoded := base64.RawURLEncoding.EncodeToString(payloadRaw)
	signingInput := jwtHeaderEncoded + "." + payloadEncoded

	mac := hmac.New(sha256.New, []byte(cfg.Secret))
	mac.Write([]byte(signingInput))
	sig := base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
	return signingInput + "." + sig, nil
}

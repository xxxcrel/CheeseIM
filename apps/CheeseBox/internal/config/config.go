package config

import "os"

const (
	DefaultAPIBaseURL      = "http://127.0.0.1:18079"
	DefaultTCPAddr         = "127.0.0.1:5148"
	DefaultDeviceID        = "cheesebox-dev"
	DefaultPlatform        = "cli"
	DefaultServerAPISecret = "cheeseim-dev-server-secret-change-in-production-32bytes"
)

// RuntimeConfig 保存 CheeseBox 运行时端点、设备身份与可选联调凭据。
type RuntimeConfig struct {
	APIBaseURL      string
	TCPAddr         string
	DeviceID        string
	Platform        string
	TokenSecret     string
	ServerAPISecret string
}

func LoadRuntimeConfig() RuntimeConfig {
	return RuntimeConfig{
		APIBaseURL:      valueOrDefault("CHEESEBOX_API_BASE_URL", DefaultAPIBaseURL),
		TCPAddr:         valueOrDefault("CHEESEBOX_TCP_ADDR", DefaultTCPAddr),
		DeviceID:        valueOrDefault("CHEESEBOX_DEVICE_ID", DefaultDeviceID),
		Platform:        valueOrDefault("CHEESEBOX_PLATFORM", DefaultPlatform),
		TokenSecret:     valueOrDefault("CHEESEIM_TOKEN_SECRET", ""),
		ServerAPISecret: valueOrDefault("CHEESEIM_SERVER_API_SECRET", DefaultServerAPISecret),
	}
}

func valueOrDefault(key, fallback string) string {
	if value, ok := os.LookupEnv(key); ok && value != "" {
		return value
	}
	return fallback
}

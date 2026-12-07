package config

import "os"

const (
	defaultAPIBaseURL = "http://127.0.0.1:18079"
	defaultTCPAddr    = "127.0.0.1:5148"
	defaultDeviceID   = "cheesebox-dev"
	defaultPlatform   = "cli"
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
		APIBaseURL:      valueOrDefault("CHEESEBOX_API_BASE_URL", defaultAPIBaseURL),
		TCPAddr:         valueOrDefault("CHEESEBOX_TCP_ADDR", defaultTCPAddr),
		DeviceID:        valueOrDefault("CHEESEBOX_DEVICE_ID", defaultDeviceID),
		Platform:        valueOrDefault("CHEESEBOX_PLATFORM", defaultPlatform),
		TokenSecret:     valueOrDefault("CHEESEIM_TOKEN_SECRET", ""),
		ServerAPISecret: valueOrDefault("CHEESEIM_SERVER_API_SECRET", ""),
	}
}

func valueOrDefault(key, fallback string) string {
	if value, ok := os.LookupEnv(key); ok && value != "" {
		return value
	}
	return fallback
}

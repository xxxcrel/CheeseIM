package config

import (
	"crypto/rand"
	"encoding/hex"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

const (
	DefaultAPIBaseURL      = "http://127.0.0.1:18079"
	DefaultTCPAddr         = "127.0.0.1:5148"
	DefaultServerAPISecret = "cheeseim-dev-server-secret-change-in-production-32bytes"
	DefaultTimeout         = 15 * time.Second
)

// Config 描述 CheeseDesk 桌面端运行时连接与本地目录配置。
type Config struct {
	APIBaseURL      string
	TCPAddr         string
	DeviceID        string
	Platform        string
	DataDir         string
	Timeout         time.Duration
	ServerAPISecret string
}

// Load 从环境变量加载配置，未配置时使用 all-in-one 本地默认参数。
func Load() Config {
	dataDir := strings.TrimSpace(os.Getenv("CHEESEDESK_DATA_DIR"))
	if dataDir == "" {
		if home, err := os.UserHomeDir(); err == nil {
			dataDir = filepath.Join(home, ".cheesedesk")
		} else {
			dataDir = ".cheesedesk"
		}
	}
	deviceID := strings.TrimSpace(os.Getenv("CHEESEDESK_DEVICE_ID"))
	if deviceID == "" {
		deviceID = loadOrCreateDeviceID(dataDir)
	}
	platform := strings.TrimSpace(os.Getenv("CHEESEDESK_PLATFORM"))
	if platform == "" {
		platform = detectPlatform()
	}
	return Config{
		APIBaseURL:      envOrDefault("CHEESEDESK_API_BASE_URL", DefaultAPIBaseURL),
		TCPAddr:         envOrDefault("CHEESEDESK_TCP_ADDR", DefaultTCPAddr),
		DeviceID:        deviceID,
		Platform:        platform,
		DataDir:         dataDir,
		Timeout:         DefaultTimeout,
		ServerAPISecret: envOrDefault("CHEESEIM_SERVER_API_SECRET", DefaultServerAPISecret),
	}
}

func envOrDefault(key, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return fallback
}

func detectPlatform() string {
	switch runtime.GOOS {
	case "darwin":
		return "macos"
	case "windows":
		return "windows"
	case "linux":
		return "linux"
	default:
		return "cli"
	}
}

func loadOrCreateDeviceID(dataDir string) string {
	_ = os.MkdirAll(dataDir, 0755)
	idFile := filepath.Join(dataDir, "device_id")
	if raw, err := os.ReadFile(idFile); err == nil {
		if id := strings.TrimSpace(string(raw)); id != "" {
			return id
		}
	}
	buf := make([]byte, 8)
	_, _ = rand.Read(buf)
	id := "desk-" + hex.EncodeToString(buf)
	_ = os.WriteFile(idFile, []byte(id), 0600)
	return id
}

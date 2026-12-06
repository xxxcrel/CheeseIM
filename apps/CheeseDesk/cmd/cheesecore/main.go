package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"

	"github.com/cheeseim/cheesedesk/internal/config"
	"github.com/cheeseim/cheesedesk/internal/core"
	"github.com/cheeseim/cheesedesk/internal/ipc"
)

func main() {
	var (
		socketPath   string
		dataDir      string
		apiBaseURL   string
		tcpAddr      string
		parentStdin  bool
	)
	flag.StringVar(&socketPath, "socket", "", "Unix domain socket path")
	flag.StringVar(&dataDir, "data-dir", "", "Override local SQLite and preferences directory")
	flag.StringVar(&apiBaseURL, "api", "", "Override CheeseIM HTTP API base URL")
	flag.StringVar(&tcpAddr, "tcp", "", "Override CheeseIM TCP gateway address")
	flag.BoolVar(&parentStdin, "parent-stdin", false, "Exit gracefully when parent closes stdin")
	flag.Parse()

	cfg := config.Load()
	if dataDir != "" {
		cfg.DataDir = dataDir
	}
	if apiBaseURL != "" {
		cfg.APIBaseURL = apiBaseURL
	}
	if tcpAddr != "" {
		cfg.TCPAddr = tcpAddr
	}
	if socketPath == "" {
		// 使用 /tmp 短路径规避 macOS sockaddr_un.sun_path 104 字节长度限制；权限由 ipc.Server 限制为 0600。
		socketPath = filepath.Join("/tmp", fmt.Sprintf("cheesecore-%d-%d.sock", os.Getuid(), os.Getpid()))
	}

	rt := core.New(cfg)
	defer rt.Close()

	ctx, cancel := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer cancel()

	if parentStdin {
		go func() {
			_, _ = io.Copy(io.Discard, os.Stdin)
			cancel()
		}()
	}

	srv := ipc.NewServer(rt, socketPath, cancel)
	if err := srv.Listen(); err != nil {
		fmt.Fprintf(os.Stderr, "cheesecore listen error: %v\n", err)
		os.Exit(1)
	}
	defer srv.Close()

	ready, _ := json.Marshal(map[string]any{
		"ready":  true,
		"socket": socketPath,
		"pid":    os.Getpid(),
	})
	fmt.Println(string(ready))

	if err := srv.Serve(ctx); err != nil {
		fmt.Fprintf(os.Stderr, "cheesecore serve error: %v\n", err)
		os.Exit(1)
	}
}

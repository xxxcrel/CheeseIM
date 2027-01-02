package main

import (
	"context"
	"flag"
	"fmt"
	"os"
	"os/signal"
	"syscall"

	"github.com/cheeseim/agent-core/daemon"
	"github.com/cheeseim/agent-core/store"
)

func main() {
	hostKindFlag := flag.String("host-kind", string(store.HostCheeseAgentD), "runtime host kind (cheeseagentd|cheesedesk)")
	dataDirFlag := flag.String("data-dir", "", "shared state directory (default ~/.cheeseim/agents)")
	worktreesDirFlag := flag.String("worktrees-dir", "", "managed worktrees directory (default ~/.cheeseim/worktrees)")
	listenFlag := flag.String("listen", "127.0.0.1:0", "loopback listen address")
	flag.Parse()

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	srv, err := daemon.NewServer(daemon.Config{
		HostKind:     store.HostKind(*hostKindFlag),
		DataDir:      *dataDirFlag,
		WorktreesDir: *worktreesDirFlag,
		ListenAddr:   *listenFlag,
		OnYieldComplete: func() {
			stop()
		},
	})
	if err != nil {
		fmt.Fprintf(os.Stderr, "cheeseagentd init failed: %v\n", err)
		os.Exit(1)
	}
	if err := srv.Start(ctx); err != nil {
		fmt.Fprintf(os.Stderr, "cheeseagentd start failed: %v\n", err)
		os.Exit(1)
	}

	fmt.Fprintf(os.Stdout, "cheeseagentd listening on %s (hostKind=%s pid=%d)\n", srv.Addr(), *hostKindFlag, os.Getpid())

	select {
	case <-ctx.Done():
		_ = srv.Close()
	case <-srv.Done():
	}
}

package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/cheeseim/cheesebot/internal/agent"
	"github.com/cheeseim/cheesebot/internal/config"
	"github.com/cheeseim/cheesebot/internal/dedup"
	"github.com/cheeseim/cheesebot/internal/protocol"
	"github.com/cheeseim/cheesebot/internal/sender"
	"github.com/cheeseim/cheesebot/internal/webhook"
	"github.com/cheeseim/cheeseim-go-sdk/client"
)

type stringSliceFlag []string

func (s *stringSliceFlag) String() string { return strings.Join(*s, ",") }
func (s *stringSliceFlag) Set(val string) error {
	*s = append(*s, val)
	return nil
}

func main() {
	logger := slog.New(slog.NewTextHandler(os.Stderr, nil))
	if len(os.Args) < 2 {
		usage()
		os.Exit(2)
	}
	var err error
	switch os.Args[1] {
	case "send-ci":
		err = runSendCI(os.Args[2:], logger)
	case "send-card":
		err = runSendCard(os.Args[2:], logger)
	case "detect-agents":
		err = runDetectAgents(os.Args[2:])
	case "agent":
		err = runAgent(os.Args[2:], logger)
	case "serve":
		err = runServe(os.Args[2:], logger)
	case "-h", "--help", "help":
		usage()
		return
	default:
		usage()
		err = fmt.Errorf("unknown subcommand %q", os.Args[1])
	}
	if err != nil {
		logger.Error("cheesebot exited with error", "err", err)
		os.Exit(1)
	}
}

func usage() {
	fmt.Fprintln(os.Stderr, "Usage: cheesebot <send-ci|send-card|detect-agents|agent|serve> [flags]")
}

func runDetectAgents(args []string) error {
	fs := flag.NewFlagSet("detect-agents", flag.ContinueOnError)
	jsonOut := fs.Bool("json", false, "Output JSON format")
	if err := fs.Parse(args); err != nil {
		return err
	}
	found := agent.DetectLocalAgents()
	if *jsonOut {
		enc := json.NewEncoder(os.Stdout)
		enc.SetIndent("", "  ")
		return enc.Encode(found)
	}
	for _, item := range found {
		status := "missing"
		if item.Present {
			status = item.Path
		}
		fmt.Printf("%-10s %-18s %-14s %s\n", item.ID, item.Name, item.Runner, status)
	}
	return nil
}

func runAgent(args []string, logger *slog.Logger) error {
	fs := flag.NewFlagSet("agent", flag.ContinueOnError)
	configPath := fs.String("c", "cheesebot.json", "Path to cheesebot.json")
	if err := fs.Parse(args); err != nil {
		return err
	}
	cfg, err := config.Load(*configPath)
	if err != nil {
		return err
	}
	cfg.Agent.Enabled = true
	token, err := cfg.BotToken()
	if err != nil {
		return err
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	loginCtx, cancelLogin := context.WithTimeout(ctx, 20*time.Second)
	defer cancelLogin()
	snd, err := sender.NewSDKSender(loginCtx, client.Config{
		APIBaseURL: cfg.IM.APIBaseURL,
		TCPAddr:    cfg.IM.TCPAddr,
		DeviceID:   cfg.IM.DeviceID,
		Platform:   cfg.IM.Platform,
		Timeout:    15 * time.Second,
	}, token)
	if err != nil {
		return err
	}
	defer func() { _ = snd.Close() }()

	return startAgentLoop(ctx, cfg.Agent, snd, logger)
}

func startAgentLoop(ctx context.Context, agentCfg config.AgentConfig, snd *sender.SDKSender, logger *slog.Logger) error {
	runner, err := agent.BuildRunnerFromConfig(agentCfg)
	if err != nil {
		return err
	}
	ledger, err := agent.OpenTaskLedger(agentCfg.LedgerFile)
	if err != nil {
		return err
	}
	imClient := snd.Client()
	worker := agent.NewWorker(agentCfg, imClient.CurrentUserID(), ledger, runner, snd, logger)
	if err := worker.RecoverPending(ctx); err != nil {
		logger.Warn("agent startup recovery warning", "err", err)
	}
	logger.Info("cheeseagent worker online", "bot_user_id", imClient.CurrentUserID(), "runner", runner.Name(), "mention", agentCfg.MentionPrefix)
	for {
		select {
		case <-ctx.Done():
			return nil
		case ev, ok := <-imClient.Events():
			if !ok {
				return nil
			}
			worker.HandleEvent(ctx, ev)
		}
	}
}

func runSendCard(args []string, logger *slog.Logger) error {
	fs := flag.NewFlagSet("send-card", flag.ContinueOnError)
	apiBaseURL := fs.String("api-base-url", envOr("CHEESEBOT_API_BASE_URL", ""), "CheeseIM HTTP API base URL")
	tcpAddr := fs.String("tcp-addr", envOr("CHEESEBOT_TCP_ADDR", ""), "CheeseIM TCP gateway address")
	tokenEnv := fs.String("token-env", envOr("CHEESEBOT_TOKEN_ENV", "CHEESEBOT_BOT_TOKEN"), "Env var name holding Bot IM Token")
	groupID := fs.String("group-id", envOr("CHEESEBOT_GROUP_ID", ""), "Target group ID")
	cardFile := fs.String("card-file", "", "Optional JSON file containing a CardMessage")
	template := fs.String("template", "", "Card template (alert|release|digest|custom)")
	tone := fs.String("tone", "", "Card tone (amber|emerald|rose|sky|violet|slate)")
	title := fs.String("title", "", "Card title")
	subtitle := fs.String("subtitle", "", "Card subtitle (optional)")
	badge := fs.String("badge", "", "Card badge label (optional)")
	body := fs.String("body", "", "Card body markdown subset (optional)")
	var metricsRaw, fieldsRaw, actionsRaw, trustedDomains stringSliceFlag
	fs.Var(&metricsRaw, "metric", "Repeatable KPI metric in Label|Value format")
	fs.Var(&fieldsRaw, "field", "Repeatable KV field in Key|Value format")
	fs.Var(&actionsRaw, "action", "Repeatable HTTPS action button in Label|https://... format")
	fs.Var(&trustedDomains, "trusted-domain", "Repeatable trusted domain for action URLs")
	if err := fs.Parse(args); err != nil {
		return err
	}

	if strings.TrimSpace(*apiBaseURL) == "" || strings.TrimSpace(*tcpAddr) == "" || strings.TrimSpace(*groupID) == "" {
		return errors.New("api-base-url, tcp-addr and group-id are required")
	}
	token := strings.TrimSpace(os.Getenv(strings.TrimSpace(*tokenEnv)))
	if token == "" {
		return fmt.Errorf("env %s is not set or empty", *tokenEnv)
	}

	var card protocol.CardMessage
	if path := strings.TrimSpace(*cardFile); path != "" {
		raw, err := os.ReadFile(path)
		if err != nil {
			return fmt.Errorf("read card-file %s: %w", path, err)
		}
		if err := json.Unmarshal(raw, &card); err != nil {
			return fmt.Errorf("parse card-file %s: %w", path, err)
		}
	}
	if v := strings.TrimSpace(*template); v != "" {
		card.Template = v
	}
	if card.Template == "" {
		card.Template = protocol.CardTemplateCustom
	}
	if v := strings.TrimSpace(*tone); v != "" {
		card.Tone = v
	}
	if card.Tone == "" {
		card.Tone = protocol.CardToneAmber
	}
	if v := strings.TrimSpace(*title); v != "" {
		card.Title = v
	}
	if v := strings.TrimSpace(*subtitle); v != "" {
		card.Subtitle = v
	}
	if v := strings.TrimSpace(*badge); v != "" {
		card.Badge = v
	}
	if *body != "" {
		card.Body = *body
	}
	for _, raw := range metricsRaw {
		label, val, err := parsePairFlag("metric", raw)
		if err != nil {
			return err
		}
		card.Metrics = append(card.Metrics, protocol.CardMetric{Label: label, Value: val})
	}
	for _, raw := range fieldsRaw {
		key, val, err := parsePairFlag("field", raw)
		if err != nil {
			return err
		}
		card.Fields = append(card.Fields, protocol.CardField{Key: key, Value: val})
	}
	for _, raw := range actionsRaw {
		label, url, err := parsePairFlag("action", raw)
		if err != nil {
			return err
		}
		card.Actions = append(card.Actions, protocol.CardAction{Label: label, URL: url})
	}
	if len(trustedDomains) > 0 {
		card.TrustedDomains = append(card.TrustedDomains, trustedDomains...)
	}

	payload, err := protocol.FormatCardMessage(card)
	if err != nil {
		return err
	}
	clientMsgID := protocol.DeterministicCardMsgID(card)

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	snd, err := sender.NewSDKSender(ctx, client.Config{
		APIBaseURL: *apiBaseURL,
		TCPAddr:    *tcpAddr,
		DeviceID:   "cheesebot-cli",
		Platform:   "bot",
		Timeout:    15 * time.Second,
	}, token)
	if err != nil {
		return err
	}
	defer func() { _ = snd.Close() }()

	if err := snd.SendGroupText(ctx, clientMsgID, *groupID, payload); err != nil {
		return err
	}
	logger.Info("card message sent", "group_id", *groupID, "client_msg_id", clientMsgID, "template", card.Template, "tone", card.Tone)
	return nil
}

func parsePairFlag(name, raw string) (string, string, error) {
	idx := strings.IndexByte(raw, '|')
	if idx <= 0 || idx+1 >= len(raw) {
		return "", "", fmt.Errorf("invalid -%s %q (expect Left|Right)", name, raw)
	}
	return strings.TrimSpace(raw[:idx]), strings.TrimSpace(raw[idx+1:]), nil
}

func runSendCI(args []string, logger *slog.Logger) error {
	fs := flag.NewFlagSet("send-ci", flag.ContinueOnError)
	apiBaseURL := fs.String("api-base-url", envOr("CHEESEBOT_API_BASE_URL", ""), "CheeseIM HTTP API base URL")
	tcpAddr := fs.String("tcp-addr", envOr("CHEESEBOT_TCP_ADDR", ""), "CheeseIM TCP gateway address")
	tokenEnv := fs.String("token-env", envOr("CHEESEBOT_TOKEN_ENV", "CHEESEBOT_BOT_TOKEN"), "Env var name holding Bot IM Token")
	groupID := fs.String("group-id", envOr("CHEESEBOT_GROUP_ID", ""), "Target group ID")
	source := fs.String("source", envOr("CHEESEBOT_CI_SOURCE", protocol.SourceGeneric), "CI source")
	project := fs.String("project", envOr("CHEESEBOT_CI_PROJECT", ""), "Normalized project path")
	pipeline := fs.String("pipeline", envOr("CHEESEBOT_CI_PIPELINE", ""), "Pipeline or workflow name")
	status := fs.String("status", envOr("CHEESEBOT_CI_STATUS", ""), "CI status")
	runID := fs.String("run-id", envOr("CHEESEBOT_CI_RUN_ID", ""), "Run identifier")
	version := fs.Int64("version", 0, "Monotonic positive run version (optional)")
	branch := fs.String("branch", envOr("CHEESEBOT_CI_BRANCH", ""), "Git branch (optional)")
	rev := fs.String("rev", envOr("CHEESEBOT_CI_REV", ""), "Commit SHA 40/64 hex (optional)")
	duration := fs.String("duration", envOr("CHEESEBOT_CI_DURATION", ""), "Duration text (optional)")
	buildURL := fs.String("url", envOr("CHEESEBOT_CI_URL", ""), "HTTPS build detail URL (optional)")
	summary := fs.String("summary", envOr("CHEESEBOT_CI_SUMMARY", ""), "Summary text (optional)")
	stateFile := fs.String("state-file", envOr("CHEESEBOT_STATE_FILE", ""), "Optional dedup state JSON file")
	if err := fs.Parse(args); err != nil {
		return err
	}

	if strings.TrimSpace(*apiBaseURL) == "" || strings.TrimSpace(*tcpAddr) == "" || strings.TrimSpace(*groupID) == "" {
		return errors.New("api-base-url, tcp-addr and group-id are required")
	}
	token := strings.TrimSpace(os.Getenv(strings.TrimSpace(*tokenEnv)))
	if token == "" {
		return fmt.Errorf("env %s is not set or empty", *tokenEnv)
	}

	store, err := dedup.Open(*stateFile)
	if err != nil {
		return err
	}

	ev := protocol.CIEvent{
		Source:   strings.TrimSpace(*source),
		Project:  strings.TrimSpace(*project),
		Pipeline: strings.TrimSpace(*pipeline),
		Status:   strings.TrimSpace(*status),
		RunID:    strings.TrimSpace(*runID),
		Version:  *version,
		Branch:   strings.TrimSpace(*branch),
		Rev:      strings.TrimSpace(*rev),
		Duration: strings.TrimSpace(*duration),
		URL:      strings.TrimSpace(*buildURL),
		Summary:  *summary,
	}

	prepared, clientMsgID, shouldSend := store.PrepareEvent(ev)
	if !shouldSend {
		logger.Info("ci event skipped as duplicate", "client_msg_id", clientMsgID)
		return nil
	}
	payload, err := protocol.FormatCIEvent(prepared)
	if err != nil {
		return err
	}

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	snd, err := sender.NewSDKSender(ctx, client.Config{
		APIBaseURL: *apiBaseURL,
		TCPAddr:    *tcpAddr,
		DeviceID:   "cheesebot-cli",
		Platform:   "bot",
		Timeout:    15 * time.Second,
	}, token)
	if err != nil {
		return err
	}
	defer func() { _ = snd.Close() }()

	if err := snd.SendGroupText(ctx, clientMsgID, *groupID, payload); err != nil {
		return err
	}
	if err := store.MarkSent(prepared, clientMsgID); err != nil {
		return err
	}
	logger.Info("ci event sent", "group_id", *groupID, "client_msg_id", clientMsgID, "status", prepared.Status)
	return nil
}

func runServe(args []string, logger *slog.Logger) error {
	fs := flag.NewFlagSet("serve", flag.ContinueOnError)
	configPath := fs.String("c", "cheesebot.json", "Path to cheesebot.json")
	if err := fs.Parse(args); err != nil {
		return err
	}

	cfg, err := config.Load(*configPath)
	if err != nil {
		return err
	}
	token, err := cfg.BotToken()
	if err != nil {
		return err
	}
	store, err := dedup.Open(cfg.StateFile)
	if err != nil {
		return err
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	loginCtx, cancelLogin := context.WithTimeout(ctx, 20*time.Second)
	defer cancelLogin()
	snd, err := sender.NewSDKSender(loginCtx, client.Config{
		APIBaseURL: cfg.IM.APIBaseURL,
		TCPAddr:    cfg.IM.TCPAddr,
		DeviceID:   cfg.IM.DeviceID,
		Platform:   cfg.IM.Platform,
		Timeout:    15 * time.Second,
	}, token)
	if err != nil {
		return err
	}
	defer func() { _ = snd.Close() }()

	if cfg.Agent.Enabled {
		go func() {
			if err := startAgentLoop(ctx, cfg.Agent, snd, logger); err != nil {
				logger.Error("agent loop exited with error", "err", err)
			}
		}()
	}

	srv := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           webhook.NewServer(cfg, store, snd, logger),
		ReadHeaderTimeout: 10 * time.Second,
	}

	errCh := make(chan error, 1)
	go func() {
		logger.Info("cheesebot webhook server listening", "addr", cfg.ListenAddr)
		if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			errCh <- err
		}
		close(errCh)
	}()

	select {
	case err := <-errCh:
		return err
	case <-ctx.Done():
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		return srv.Shutdown(shutdownCtx)
	}
}

func envOr(key, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return fallback
}

package main

import (
	"log"

	tea "github.com/charmbracelet/bubbletea"
	sdkclient "github.com/cheeseim/cheeseim-go-sdk/client"

	"github.com/cheeseim/cheesebox/internal/config"
	"github.com/cheeseim/cheesebox/internal/ui"
)

func main() {
	cfg := config.LoadRuntimeConfig()
	factory := func(c config.RuntimeConfig) ui.IMClient {
		return sdkclient.New(sdkclient.Config{
			APIBaseURL: c.APIBaseURL,
			TCPAddr:    c.TCPAddr,
			DeviceID:   c.DeviceID,
			Platform:   c.Platform,
		})
	}
	program := tea.NewProgram(ui.NewRootModelWithClientFactory(cfg, factory), tea.WithAltScreen())
	if _, err := program.Run(); err != nil {
		log.Fatal(err)
	}
}

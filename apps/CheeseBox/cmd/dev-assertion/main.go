package main

import (
	"crypto/rand"
	"encoding/hex"
	"flag"
	"fmt"
	"log"
	"os"
	"time"

	"github.com/cheeseim/cheesebox/internal/devauth"
)

func main() {
	userID := flag.String("user", "", "IM user ID (sub)")
	deviceID := flag.String("device", "cheesebox-dev", "device ID (did)")
	platformID := flag.Int("platform", 8, "platform code (pid, 8=cli)")
	lifetime := flag.Duration("lifetime", 24*time.Hour, "token lifetime")
	flag.Parse()
	secret := os.Getenv("CHEESEIM_TOKEN_SECRET")
	if secret == "" {
		secret = "cheeseim-dev-token-secret-change-in-production-32bytes"
	}
	token, err := devauth.GenerateIMToken(*userID, *deviceID, *platformID, secret, randomID(), time.Now(), *lifetime)
	if err != nil {
		log.Fatal(err)
	}
	fmt.Println(token)
}

func randomID() string {
	value := make([]byte, 16)
	if _, err := rand.Read(value); err != nil {
		log.Fatal(err)
	}
	return hex.EncodeToString(value)
}

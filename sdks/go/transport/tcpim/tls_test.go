package tcpim

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"math/big"
	"net"
	"sync/atomic"
	"testing"
	"time"

	pb "github.com/cheeseim/cheeseim-go-sdk/proto"
	gproto "google.golang.org/protobuf/proto"
)

func generateTestCert(t *testing.T, dnsNames []string, ips []net.IP) (tls.Certificate, *x509.CertPool) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate key: %v", err)
	}
	serial, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 62))
	if err != nil {
		t.Fatalf("serial: %v", err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: serial,
		Subject:      pkix.Name{CommonName: "cheeseim-test"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment | x509.KeyUsageCertSign,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true,
		IsCA:         true,
		DNSNames:     dnsNames,
		IPAddresses:  ips,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatalf("create cert: %v", err)
	}
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatalf("parse cert: %v", err)
	}
	pool := x509.NewCertPool()
	pool.AddCert(cert)
	return tls.Certificate{
		Certificate: [][]byte{der},
		PrivateKey:  key,
		Leaf:        cert,
	}, pool
}

func startTLSAuthServer(t *testing.T, cert tls.Certificate, bytesRead *atomic.Int64) (string, func()) {
	t.Helper()
	ln, err := tls.Listen("tcp", "127.0.0.1:0", &tls.Config{
		Certificates: []tls.Certificate{cert},
		MinVersion:   tls.VersionTLS12,
	})
	if err != nil {
		t.Fatalf("tls listen: %v", err)
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				_ = c.SetDeadline(time.Now().Add(2 * time.Second))
				frame, err := readFrame(c)
				if err != nil {
					return
				}
				bytesRead.Add(int64(len(frame.Payload)) + 1)
				if frame.CommandType == TCPAuthReq {
					payload, _ := gproto.Marshal(&pb.ProtoAuthResponse{UserId: "u1"})
					resp, _ := EncodeFrame(TCPAuthSuccess, frame.RequestID, time.Now().UnixMilli(), payload)
					_, _ = c.Write(resp)
				}
			}(conn)
		}
	}()
	return ln.Addr().String(), func() {
		_ = ln.Close()
		<-done
	}
}

func TestNewTLSDialerRejectsUntrustedCertWithoutAuthLeak(t *testing.T) {
	cert, _ := generateTestCert(t, []string{"localhost"}, []net.IP{net.ParseIP("127.0.0.1")})
	var received atomic.Int64
	addr, closeSrv := startTLSAuthServer(t, cert, &received)
	defer closeSrv()

	// 即使调用方误传 InsecureSkipVerify=true，NewTLSDialer 也必须强制校验证书链。
	cli := NewClient(NewTLSDialer(&tls.Config{InsecureSkipVerify: true}), time.Second)
	defer cli.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	if _, err := cli.Connect(ctx, addr, "secret-token"); err == nil {
		t.Fatal("expected TLS verification error for untrusted self-signed cert")
	}
	time.Sleep(50 * time.Millisecond)
	if received.Load() != 0 {
		t.Fatalf("expected 0 AUTH bytes written on untrusted cert, got %d", received.Load())
	}
}

func TestNewTLSDialerRejectsWrongHostnameWithoutAuthLeak(t *testing.T) {
	cert, pool := generateTestCert(t, []string{"other.example.com"}, nil)
	var received atomic.Int64
	addr, closeSrv := startTLSAuthServer(t, cert, &received)
	defer closeSrv()

	cli := NewClient(NewTLSDialer(&tls.Config{
		RootCAs:    pool,
		ServerName: "expected.example.com",
	}), time.Second)
	defer cli.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	if _, err := cli.Connect(ctx, addr, "secret-token"); err == nil {
		t.Fatal("expected TLS hostname mismatch error")
	}
	time.Sleep(50 * time.Millisecond)
	if received.Load() != 0 {
		t.Fatalf("expected 0 AUTH bytes written on hostname mismatch, got %d", received.Load())
	}
}

func TestNewTLSDialerAllowsTrustedCert(t *testing.T) {
	cert, pool := generateTestCert(t, []string{"localhost"}, []net.IP{net.ParseIP("127.0.0.1")})
	var received atomic.Int64
	addr, closeSrv := startTLSAuthServer(t, cert, &received)
	defer closeSrv()

	cli := NewClient(NewTLSDialer(&tls.Config{
		RootCAs: pool,
	}), time.Second)
	defer cli.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	userID, err := cli.Connect(ctx, addr, "valid-token")
	if err != nil {
		t.Fatalf("Connect() error = %v", err)
	}
	if userID != "u1" {
		t.Fatalf("userID = %q, want u1", userID)
	}
	if received.Load() == 0 {
		t.Fatal("expected AUTH frame to be received on trusted TLS connection")
	}
}

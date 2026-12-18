package tcpim

import (
	"net"
	"testing"
	"time"
)

func TestServerGoawayRoundTripAndDelayCap(t *testing.T) {
	orig := &ServerGoawayNotify{
		Reason:              GoawayReasonNodeDraining,
		ReconnectDelayMinMs: 1000,
		ReconnectDelayMaxMs: 15000,
		DeadlineInMs:        8000,
		EndpointHints:       []string{"10.0.0.2:19090", "10.0.0.3:19090"},
	}
	raw := EncodeServerGoawayNotify(orig)
	got, err := DecodeServerGoawayNotify(raw)
	if err != nil {
		t.Fatalf("DecodeServerGoawayNotify error: %v", err)
	}
	if got.Reason != orig.Reason || got.ReconnectDelayMinMs != orig.ReconnectDelayMinMs ||
		got.ReconnectDelayMaxMs != orig.ReconnectDelayMaxMs || got.DeadlineInMs != orig.DeadlineInMs ||
		len(got.EndpointHints) != 2 || got.EndpointHints[0] != "10.0.0.2:19090" {
		t.Fatalf("unexpected decoded goaway: %+v", got)
	}

	// deadlineInMs=8000 => 上限被钳制到 8000 - 2000 = 6000ms
	maxDelay := ComputeGoawayDelay(got, func(limit int64) int64 { return limit - 1 })
	if maxDelay != 6000*time.Millisecond {
		t.Fatalf("expected capped delay 6000ms, got %v", maxDelay)
	}
	minDelay := ComputeGoawayDelay(got, func(limit int64) int64 { return 0 })
	if minDelay != 1000*time.Millisecond {
		t.Fatalf("expected min delay 1000ms, got %v", minDelay)
	}
}

func TestClientEmitsServerGoawayEvent(t *testing.T) {
	clientConn, serverConn := net.Pipe()
	defer clientConn.Close()
	defer serverConn.Close()

	c := NewClient(nil, time.Minute)
	defer c.Close()

	go c.readLoop(clientConn)

	payload := EncodeServerGoawayNotify(&ServerGoawayNotify{
		Reason:              GoawayReasonNodeDraining,
		ReconnectDelayMinMs: 500,
		ReconnectDelayMaxMs: 2500,
		DeadlineInMs:        20000,
	})
	frame, err := EncodeFrame(CommandServerGoaway, "goaway-1", time.Now().UnixMilli(), payload)
	if err != nil {
		t.Fatalf("EncodeFrame error: %v", err)
	}
	if _, err := serverConn.Write(frame); err != nil {
		t.Fatalf("serverConn.Write error: %v", err)
	}

	select {
	case ev := <-c.Events():
		if ev.Kind != EventServerGoaway || ev.ServerGoaway == nil {
			t.Fatalf("expected EventServerGoaway, got %+v", ev)
		}
		if ev.ServerGoaway.Reason != GoawayReasonNodeDraining || ev.ServerGoaway.DeadlineInMs != 20000 {
			t.Fatalf("unexpected goaway payload: %+v", ev.ServerGoaway)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for EventServerGoaway")
	}
}

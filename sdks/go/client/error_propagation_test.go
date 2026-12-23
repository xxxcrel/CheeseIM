package client

import (
	"errors"
	"testing"

	"github.com/cheeseim/cheeseim-go-sdk/transport/tcpim"
	"github.com/cheeseim/cheeseim-go-sdk/types"
)

func TestClientPropagatesRequestIDAndIMErrorFromTransport(t *testing.T) {
	c := New(Config{})
	err := types.NewIMError(types.ErrorCodeMsgSendFailed, "blocked", "send-1004", 0)
	c.handleTransportEvent(tcpim.Event{
		Kind:      tcpim.EventError,
		RequestID: "send-1004",
		Err:       err,
	})

	ev := <-c.Events()
	if ev.Kind != types.EventKindError || ev.RequestID != "send-1004" {
		t.Fatalf("event = %#v, want EventKindError with RequestID=send-1004", ev)
	}
	var imErr *IMError
	if !errors.As(ev.Err, &imErr) {
		t.Fatalf("errors.As(ev.Err, &imErr) = false, got %T", ev.Err)
	}
	if imErr.Code != 1004 || imErr.Action != types.ErrorActionReject || imErr.RequestID != "send-1004" {
		t.Fatalf("imErr = %+v", imErr)
	}
}

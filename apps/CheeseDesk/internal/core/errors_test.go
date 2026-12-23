package core

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"testing"

	"github.com/cheeseim/cheeseim-go-sdk/transport/httpapi"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

func TestExtractAndMarshalBridgeErrorPreservesCodesAndRequestID(t *testing.T) {
	imErr := sdktypes.NewIMError(sdktypes.ErrorCodeMessageRevokeWindowExpired, "expired", "req-1501", 409)
	got := ExtractBridgeError(imErr)
	if got.Code != 1501 || got.ErrorName != "MESSAGE_REVOKE_WINDOW_EXPIRED" || got.RequestID != "req-1501" || got.HTTPStatus != 409 || got.Kind != "platform" {
		t.Fatalf("ExtractBridgeError(imErr) = %+v", got)
	}

	raw := MarshalBridgeError(imErr)
	var decoded BridgeError
	if err := json.Unmarshal(raw, &decoded); err != nil {
		t.Fatalf("Unmarshal(MarshalBridgeError) error = %v", err)
	}
	if decoded.Code != 1501 || decoded.RequestID != "req-1501" {
		t.Fatalf("decoded = %+v, want code=1501 requestId=req-1501", decoded)
	}

	unknownErr := sdktypes.NewIMError(9999, "future", "req-9999", 502)
	gotUnknown := ExtractBridgeError(unknownErr)
	if gotUnknown.Code != 9999 || gotUnknown.RequestID != "req-9999" || gotUnknown.Kind != "platform" {
		t.Fatalf("ExtractBridgeError(unknown) = %+v", gotUnknown)
	}

	proxyErr := &httpapi.UnexpectedStatusError{
		StatusCode: 502,
		RequestID:  "gw-502",
		Err:        httpapi.ErrInvalidErrorResponse,
	}
	gotProxy := ExtractBridgeError(proxyErr)
	if gotProxy.Kind != "non_json" || gotProxy.HTTPStatus != 502 || gotProxy.RequestID != "gw-502" || gotProxy.Message != "" {
		t.Fatalf("ExtractBridgeError(proxyErr) = %+v", gotProxy)
	}

	netErr := &net.OpError{Op: "dial", Net: "tcp", Err: errors.New("connection refused")}
	gotNet := ExtractBridgeError(netErr)
	if gotNet.Kind != "network" {
		t.Fatalf("ExtractBridgeError(netErr) = %+v, want network", gotNet)
	}

	timeoutErr := context.DeadlineExceeded
	gotTimeout := ExtractBridgeError(timeoutErr)
	if gotTimeout.Kind != "network" {
		t.Fatalf("ExtractBridgeError(DeadlineExceeded) = %+v, want network", gotTimeout)
	}
}

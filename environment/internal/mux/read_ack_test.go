package mux

import (
	"context"
	"errors"
	"io"
	"testing"
	"time"
)

func TestWaitPeerReadRequiresStreamCredit(t *testing.T) {
	client, server := pairedSessions(t)
	ctx, cancel := context.WithTimeout(t.Context(), sessionTestTimeout)
	defer cancel()
	out, err := client.OpenStream(ctx, "control", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	in, err := server.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err := in.Accept(nil); err != nil {
		t.Fatal(err)
	}
	if _, err := out.WaitOpen(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := out.Write([]byte("ready")); err != nil {
		t.Fatal(err)
	}
	short, stop := context.WithTimeout(ctx, 10*time.Millisecond)
	defer stop()
	if err := out.WaitPeerRead(short); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("unread frame unexpectedly acknowledged: %v", err)
	}
	if _, err := io.ReadFull(in, make([]byte, len("ready"))); err != nil {
		t.Fatal(err)
	}
	if err := out.WaitPeerRead(ctx); err != nil {
		t.Fatal(err)
	}
}

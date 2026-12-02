package acp

import (
	"context"
	"errors"
	"io"
	"testing"
	"time"
)

func TestRPCDeadlineCoversBlockedStdinWrite(t *testing.T) {
	for _, method := range []struct {
		name string
		send func(context.Context, *RPCClient) error
	}{
		{"request", func(ctx context.Context, cl *RPCClient) error {
			return cl.Call(ctx, "session/prompt", nil, nil)
		}},
		{"cancel notification", func(ctx context.Context, cl *RPCClient) error {
			return cl.NotifyContext(ctx, "session/cancel", nil)
		}},
	} {
		t.Run(method.name, func(t *testing.T) {
			stdinRead, stdinWrite := io.Pipe()
			stdoutRead, stdoutWrite := io.Pipe()
			defer stdinRead.Close()
			defer stdoutWrite.Close()
			cl := NewPipeRPC(stdinWrite, stdoutRead, nil, RPCOptions{})
			defer cl.Close()

			ctx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
			defer cancel()
			result := make(chan error, 1)
			go func() { result <- method.send(ctx, cl) }()
			// Consume only one byte to make sure the write has started and cannot complete.
			firstByte := make(chan error, 1)
			go func() {
				_, err := io.ReadFull(stdinRead, make([]byte, 1))
				firstByte <- err
			}()
			select {
			case err := <-firstByte:
				if err != nil {
					t.Fatal(err)
				}
			case <-time.After(2 * time.Second):
				t.Fatal("the RPC writer did not start")
			}
			select {
			case err := <-result:
				if !errors.Is(err, context.DeadlineExceeded) {
					t.Fatalf("got %v, want deadline exceeded", err)
				}
			case <-time.After(2 * time.Second):
				t.Fatal("blocked stdin write ignored the RPC deadline")
			}
			if cl.Alive() {
				t.Fatal("partially written frame left the RPC transport active")
			}
		})
	}
}

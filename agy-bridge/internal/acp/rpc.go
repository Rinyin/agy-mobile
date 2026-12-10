package acp

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os/exec"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	// CodeAuthRequired is the ACP JSON-RPC error code when `agy` is not logged in.
	CodeAuthRequired = -32000
)

var (
	ErrClientClosed = errors.New("acp rpc client closed")
	ErrAuthRequired = errors.New("agy authentication required")
)

// RPCError represents a JSON-RPC 2.0 error object.
type RPCError struct {
	Code    int             `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data,omitempty"`
}

func (e *RPCError) Error() string {
	if e == nil {
		return ""
	}
	return fmt.Sprintf("json-rpc error %d: %s", e.Code, e.Message)
}

// IsAuthRequiredError reports whether err represents ACP -32000 authentication required.
func IsAuthRequiredError(err error) bool {
	if errors.Is(err, ErrAuthRequired) {
		return true
	}
	var rpcErr *RPCError
	if errors.As(err, &rpcErr) {
		if rpcErr.Code == CodeAuthRequired {
			return true
		}
		lower := strings.ToLower(rpcErr.Message)
		if strings.Contains(lower, "auth") && (strings.Contains(lower, "required") || strings.Contains(lower, "login") || strings.Contains(lower, "unauthenticated")) {
			return true
		}
	}
	return false
}

type rpcEnvelope struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id,omitempty"`
	Method  string          `json:"method,omitempty"`
	Params  json.RawMessage `json:"params,omitempty"`
	Result  json.RawMessage `json:"result,omitempty"`
	Error   *RPCError       `json:"error,omitempty"`
}

type rpcResponse struct {
	Result json.RawMessage
	Err    error
}

const (
	writeWaiting = iota
	writeStarted
	writeFinished
	writeCancelled
)

type rpcWrite struct {
	data   []byte
	state  atomic.Uint32
	result chan error
}

// NotificationHandler receives server-to-client JSON-RPC notifications (e.g., session/update).
type NotificationHandler func(method string, params json.RawMessage)

// RequestHandler handles server-to-client JSON-RPC requests (e.g., session/request_permission).
// Returned result is marshaled into the JSON-RPC response; if rpcErr != nil, an error response is sent.
// Importantly, RequestHandler is invoked in its own goroutine and may wait indefinitely (e.g., permission approval).
type RequestHandler func(ctx context.Context, id json.RawMessage, method string, params json.RawMessage) (any, *RPCError)

// RPCClient manages a single NDJSON JSON-RPC 2.0 stream over stdio pipes.
type RPCClient struct {
	stdin  io.WriteCloser
	stdout io.ReadCloser
	stderr io.ReadCloser
	cmd    *exec.Cmd
	logger *slog.Logger
	label  string

	onNotify  NotificationHandler
	onRequest RequestHandler
	onExit    func(err error)

	writes         chan *rpcWrite
	closeStdinOnce sync.Once
	nextID         atomic.Int64

	pendingMu sync.Mutex
	pending   map[string]chan rpcResponse

	ctx     context.Context
	cancel  context.CancelFunc
	closed  atomic.Bool
	doneCh  chan struct{}
	exitMu  sync.Mutex
	exitErr error
}

// RPCOptions configures an RPCClient.
type RPCOptions struct {
	Label     string
	Logger    *slog.Logger
	Dir       string
	Env       []string
	OnNotify  NotificationHandler
	OnRequest RequestHandler
	OnExit    func(err error)
}

// StartProcessRPC spawns an external command and attaches an NDJSON JSON-RPC 2.0 client to its stdio.
func StartProcessRPC(cmd *exec.Cmd, opts RPCOptions) (*RPCClient, error) {
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, fmt.Errorf("create stdin pipe: %w", err)
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		_ = stdin.Close()
		return nil, fmt.Errorf("create stdout pipe: %w", err)
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		_ = stdin.Close()
		_ = stdout.Close()
		return nil, fmt.Errorf("create stderr pipe: %w", err)
	}

	if err := cmd.Start(); err != nil {
		return nil, fmt.Errorf("start process %q: %w", cmd.Path, err)
	}

	c := newRPCClient(stdin, stdout, stderr, cmd, opts)
	return c, nil
}

// NewPipeRPC constructs an RPCClient over arbitrary stdio streams (useful for unit tests with mock processes).
func NewPipeRPC(stdin io.WriteCloser, stdout, stderr io.ReadCloser, opts RPCOptions) *RPCClient {
	return newRPCClient(stdin, stdout, stderr, nil, opts)
}

func newRPCClient(stdin io.WriteCloser, stdout, stderr io.ReadCloser, cmd *exec.Cmd, opts RPCOptions) *RPCClient {
	logger := opts.Logger
	if logger == nil {
		logger = slog.Default()
	}
	label := opts.Label
	if label == "" {
		label = "acp"
	}
	ctx, cancel := context.WithCancel(context.Background())
	c := &RPCClient{
		stdin:     stdin,
		stdout:    stdout,
		stderr:    stderr,
		cmd:       cmd,
		logger:    logger,
		label:     label,
		onNotify:  opts.OnNotify,
		onRequest: opts.OnRequest,
		onExit:    opts.OnExit,
		pending:   make(map[string]chan rpcResponse),
		writes:    make(chan *rpcWrite),
		ctx:       ctx,
		cancel:    cancel,
		doneCh:    make(chan struct{}),
	}

	if stderr != nil {
		go c.drainStderr()
	}
	go c.writeLoop()
	go c.readLoop()
	return c
}

// Call sends a JSON-RPC 2.0 request and waits for its response until ctx expires or the client closes.
func (c *RPCClient) Call(ctx context.Context, method string, params any, out any) error {
	if c.closed.Load() {
		return ErrClientClosed
	}

	idNum := c.nextID.Add(1)
	idRaw := json.RawMessage(fmt.Sprintf("%d", idNum))
	idKey := canonicalIDKey(idRaw)

	ch := make(chan rpcResponse, 1)
	c.pendingMu.Lock()
	if c.closed.Load() {
		c.pendingMu.Unlock()
		return ErrClientClosed
	}
	c.pending[idKey] = ch
	c.pendingMu.Unlock()

	cleanup := func() {
		c.pendingMu.Lock()
		delete(c.pending, idKey)
		c.pendingMu.Unlock()
	}

	var paramsRaw json.RawMessage
	if params != nil {
		b, err := json.Marshal(params)
		if err != nil {
			cleanup()
			return fmt.Errorf("marshal params for %s: %w", method, err)
		}
		paramsRaw = b
	}

	frame := rpcEnvelope{
		JSONRPC: "2.0",
		ID:      idRaw,
		Method:  method,
		Params:  paramsRaw,
	}
	writeCtx, cancelWrite := context.WithTimeout(ctx, timeoutSessionOp)
	err := c.writeFrame(writeCtx, frame)
	cancelWrite()
	if err != nil {
		cleanup()
		return fmt.Errorf("write request %s: %w", method, err)
	}

	var resp rpcResponse
	select {
	case resp = <-ch:
	case <-ctx.Done():
		cleanup()
		return ctx.Err()
	case <-c.ctx.Done():
		// Process exit can race with delivery of a final response already read from stdout.
		select {
		case resp = <-ch:
		default:
			cleanup()
			return c.getExitErr()
		}
	}
	if resp.Err != nil {
		return resp.Err
	}
	if out != nil && len(resp.Result) > 0 && !bytes.Equal(bytes.TrimSpace(resp.Result), []byte("null")) {
		if err := json.Unmarshal(resp.Result, out); err != nil {
			return fmt.Errorf("unmarshal result for %s: %w", method, err)
		}
	}
	return nil
}

// Notify sends a JSON-RPC 2.0 notification (no ID, no response expected).
func (c *RPCClient) Notify(method string, params any) error {
	return c.NotifyContext(c.ctx, method, params)
}

// NotifyContext sends a notification and bounds the time spent writing it to stdin.
func (c *RPCClient) NotifyContext(ctx context.Context, method string, params any) error {
	if c.closed.Load() {
		return ErrClientClosed
	}
	var paramsRaw json.RawMessage
	if params != nil {
		b, err := json.Marshal(params)
		if err != nil {
			return fmt.Errorf("marshal notification %s: %w", method, err)
		}
		paramsRaw = b
	}
	return c.writeFrame(ctx, rpcEnvelope{
		JSONRPC: "2.0",
		Method:  method,
		Params:  paramsRaw,
	})
}

// Done returns a channel closed when the underlying process/stream has terminated.
func (c *RPCClient) Done() <-chan struct{} {
	return c.doneCh
}

// Alive returns true if the RPC stream is still open.
func (c *RPCClient) Alive() bool {
	select {
	case <-c.doneCh:
		return false
	default:
		return !c.closed.Load()
	}
}

// IsClosed reports whether the RPC stream has been closed or its underlying process exited.
func (c *RPCClient) IsClosed() bool {
	return !c.Alive()
}

// Close gracefully closes stdin and terminates the child process if still running.
func (c *RPCClient) Close() error {
	if c.closed.Swap(true) {
		return nil
	}
	c.cancel()
	c.closeStdin()
	if c.cmd != nil && c.cmd.Process != nil {
		select {
		case <-c.doneCh:
		case <-time.After(3 * time.Second):
			_ = c.cmd.Process.Kill()
			select {
			case <-c.doneCh:
			case <-time.After(2 * time.Second):
			}
		}
	} else if c.stdout != nil {
		_ = c.stdout.Close()
	}
	return nil
}

func (c *RPCClient) closeStdin() {
	c.closeStdinOnce.Do(func() {
		if c.stdin != nil {
			go c.stdin.Close()
		}
	})
}

func (c *RPCClient) abortWrite() {
	if c.closed.Swap(true) {
		return
	}
	c.cancel()
	c.closeStdin()
	go func() {
		// A partially written JSON-RPC frame invalidates the stream. Killing the worker also
		// unblocks a synchronous OS pipe write on platforms without pipe write deadlines.
		if c.cmd != nil && c.cmd.Process != nil {
			_ = c.cmd.Process.Kill()
		} else if c.stdout != nil {
			_ = c.stdout.Close()
		}
	}()
}

func (c *RPCClient) writeFrame(ctx context.Context, v any) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	data, err := json.Marshal(v)
	if err != nil {
		return err
	}
	request := &rpcWrite{data: append(data, '\n'), result: make(chan error, 1)}
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-c.ctx.Done():
		if err := ctx.Err(); err != nil {
			return err
		}
		return ErrClientClosed
	case c.writes <- request:
	}
	select {
	case err := <-request.result:
		return err
	case <-ctx.Done():
		if !request.state.CompareAndSwap(writeWaiting, writeCancelled) && request.state.CompareAndSwap(writeStarted, writeCancelled) {
			c.abortWrite()
		}
		return ctx.Err()
	case <-c.ctx.Done():
		if err := ctx.Err(); err != nil {
			return err
		}
		return ErrClientClosed
	}
}

func (c *RPCClient) writeLoop() {
	for {
		select {
		case <-c.ctx.Done():
			return
		case request := <-c.writes:
			if !request.state.CompareAndSwap(writeWaiting, writeStarted) {
				continue
			}
			if c.closed.Load() || c.stdin == nil {
				request.result <- ErrClientClosed
				return
			}
			n, err := c.stdin.Write(request.data)
			if err == nil && n != len(request.data) {
				err = io.ErrShortWrite
			}
			request.state.Store(writeFinished)
			request.result <- err
			if err != nil {
				c.abortWrite()
				return
			}
		}
	}
}

func (c *RPCClient) drainStderr() {
	reader := bufio.NewReaderSize(c.stderr, 32*1024)
	for {
		line, err := reader.ReadString('\n')
		trimmed := strings.TrimRight(line, "\r\n")
		if trimmed != "" {
			c.logger.Info("acp stderr", "pool", c.label, "line", trimmed)
		}
		if err != nil {
			return
		}
	}
}

func (c *RPCClient) readLoop() {
	var readErr error
	defer func() {
		c.closed.Store(true)
		c.cancel()
		c.closeStdin()
		if c.cmd != nil {
			waitErr := c.cmd.Wait()
			if readErr == nil && waitErr != nil {
				readErr = waitErr
			}
		}
		if readErr == nil {
			readErr = ErrClientClosed
		}
		c.exitMu.Lock()
		c.exitErr = readErr
		c.exitMu.Unlock()

		// Fail all in-flight RPC callers.
		c.pendingMu.Lock()
		for k, ch := range c.pending {
			ch <- rpcResponse{Err: readErr}
			delete(c.pending, k)
		}
		c.pendingMu.Unlock()

		close(c.doneCh)
		if c.onExit != nil {
			c.onExit(readErr)
		}
	}()

	reader := bufio.NewReaderSize(c.stdout, 256*1024)
	for {
		line, err := reader.ReadBytes('\n')
		if len(line) > 0 {
			trimmed := bytes.TrimSpace(line)
			if len(trimmed) > 0 {
				c.handleLine(trimmed)
			}
		}
		if err != nil {
			if !errors.Is(err, io.EOF) {
				readErr = err
			}
			return
		}
	}
}

func (c *RPCClient) handleLine(line []byte) {
	// Pure NDJSON rule: ignore non-JSON stdout noise with a structured warning instead of crashing.
	if line[0] != '{' {
		c.logger.Warn("acp stdout non-json line ignored", "pool", c.label, "line", truncateLog(string(line), 256))
		return
	}

	var env rpcEnvelope
	if err := json.Unmarshal(line, &env); err != nil {
		c.logger.Warn("acp stdout malformed json line ignored", "pool", c.label, "err", err, "line", truncateLog(string(line), 256))
		return
	}

	hasID := len(env.ID) > 0 && !bytes.Equal(bytes.TrimSpace(env.ID), []byte("null"))
	hasMethod := env.Method != ""

	switch {
	case hasMethod && hasID:
		// Server -> Client JSON-RPC Request (e.g., session/request_permission).
		// Dispatch in its own goroutine so long-lived permission waits never stall stdout reading.
		reqID := append(json.RawMessage(nil), env.ID...)
		method := env.Method
		params := append(json.RawMessage(nil), env.Params...)
		go c.handleInboundRequest(reqID, method, params)

	case hasMethod && !hasID:
		// Server -> Client JSON-RPC Notification (e.g., session/update).
		if c.onNotify != nil {
			params := append(json.RawMessage(nil), env.Params...)
			c.onNotify(env.Method, params)
		}

	case !hasMethod && hasID:
		// Response to an outbound request.
		key := canonicalIDKey(env.ID)
		c.pendingMu.Lock()
		ch, ok := c.pending[key]
		if ok {
			delete(c.pending, key)
		}
		c.pendingMu.Unlock()
		if !ok {
			c.logger.Debug("acp response for unknown/expired request id", "pool", c.label, "id", key)
			return
		}
		if env.Error != nil {
			ch <- rpcResponse{Err: env.Error}
		} else {
			ch <- rpcResponse{Result: env.Result}
		}

	default:
		c.logger.Warn("acp stdout unrecognized json-rpc frame", "pool", c.label, "line", truncateLog(string(line), 256))
	}
}

func (c *RPCClient) handleInboundRequest(id json.RawMessage, method string, params json.RawMessage) {
	if c.onRequest == nil {
		ctx, cancel := context.WithTimeout(c.ctx, timeoutCancel)
		defer cancel()
		_ = c.writeFrame(ctx, rpcEnvelope{
			JSONRPC: "2.0",
			ID:      id,
			Error:   &RPCError{Code: -32601, Message: fmt.Sprintf("method %q not implemented by client", method)},
		})
		return
	}

	res, rpcErr := c.onRequest(c.ctx, id, method, params)
	if c.closed.Load() {
		return
	}
	ctx, cancel := context.WithTimeout(c.ctx, timeoutCancel)
	defer cancel()

	if rpcErr != nil {
		if err := c.writeFrame(ctx, rpcEnvelope{
			JSONRPC: "2.0",
			ID:      id,
			Error:   rpcErr,
		}); err != nil {
			c.logger.Warn("failed to send rpc error response", "pool", c.label, "method", method, "err", err)
		}
		return
	}

	var resultRaw json.RawMessage
	if res == nil {
		resultRaw = json.RawMessage(`{}`)
	} else {
		b, err := json.Marshal(res)
		if err != nil {
			c.logger.Error("failed to marshal inbound request response", "pool", c.label, "method", method, "err", err)
			_ = c.writeFrame(ctx, rpcEnvelope{
				JSONRPC: "2.0",
				ID:      id,
				Error:   &RPCError{Code: -32603, Message: "internal marshal error"},
			})
			return
		}
		resultRaw = b
	}

	if err := c.writeFrame(ctx, rpcEnvelope{
		JSONRPC: "2.0",
		ID:      id,
		Result:  resultRaw,
	}); err != nil {
		c.logger.Warn("failed to send rpc response", "pool", c.label, "method", method, "err", err)
	}
}

func (c *RPCClient) getExitErr() error {
	c.exitMu.Lock()
	defer c.exitMu.Unlock()
	if c.exitErr != nil {
		return c.exitErr
	}
	return ErrClientClosed
}

func canonicalIDKey(raw json.RawMessage) string {
	trimmed := bytes.TrimSpace(raw)
	var strVal string
	if err := json.Unmarshal(trimmed, &strVal); err == nil {
		return "s:" + strVal
	}
	var numVal json.Number
	dec := json.NewDecoder(bytes.NewReader(trimmed))
	dec.UseNumber()
	if err := dec.Decode(&numVal); err == nil {
		return "n:" + numVal.String()
	}
	return string(trimmed)
}

func truncateLog(s string, maxLen int) string {
	if len(s) <= maxLen {
		return s
	}
	return s[:maxLen] + "...(truncated)"
}

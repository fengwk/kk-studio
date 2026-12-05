package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/toolcli"
)

// Exercise the stdout/stderr boundary for a successful bind and malformed arguments.
func TestBindDoesNotExposeCredentials(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	const code, token = "sensitive-bind-code", "sensitive-test-credential"
	const id = "123e4567-e89b-12d3-a456-426614174000"
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body map[string]string
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil || body["bindCode"] != code || r.URL.RawQuery != "" {
			t.Error("binding code must be sent only in the JSON body")
		}
		_ = json.NewEncoder(w).Encode(map[string]string{
			"environmentId": id, "environmentName": "Worker", "daemonToken": token,
			"studioPublicKey": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
		})
	}))
	defer server.Close()

	input, writer, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	defer input.Close()
	if _, err := io.WriteString(writer, code+"\r\nunused line\n"); err != nil {
		t.Fatal(err)
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	var stdout, stderr bytes.Buffer
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	readCode := func() (string, error) { return readBindingCode(ctx, input, &stderr) }
	args := []string{"daemon", "bind", "--studio", server.URL, "--env", id}
	if err := run(ctx, args, &stdout, readCode); err != nil {
		t.Fatal(err)
	}
	if stdout.String() != "Environment card bound.\n" || stderr.Len() != 0 {
		t.Fatal("bind should print only a success message when stdin is a pipe")
	}
	for _, operands := range [][]string{{"--studio", server.URL + "/?" + token, "--env", id}, {"--" + code}, {"--env", token, "--studio", server.URL}} {
		err := run(ctx, append([]string{"daemon", "bind"}, operands...), &stdout, func() (string, error) {
			t.Fatal("invalid arguments must be rejected before reading the binding code")
			return "", nil
		})
		if err == nil || strings.Contains(err.Error(), code) || strings.Contains(err.Error(), token) {
			t.Fatal("invalid bind arguments must fail with a sanitized error")
		}
	}
}

// The CLI forwards the recognized operation and exact operands and prints only the handler result.
func TestExecutionCommands(t *testing.T) {
	registry := new(executionipc.Registry)
	id := executionipc.Identity{ExecutionID: "execution", TurnID: "turn"}
	handle, err := registry.Issue(id, executionipc.EnvExec, executionipc.MCPList)
	if err != nil {
		t.Fatal(err)
	}
	var got executionipc.Request
	request := make(chan executionipc.Request, 1)
	server, err := executionipc.Listen(registry, func(_ context.Context, identity executionipc.Identity, req executionipc.Request) (json.RawMessage, error) {
		if id != identity {
			t.Error("unexpected execution identity")
		}
		if req.Operation == executionipc.MCPList {
			return nil, executionipc.ErrUnavailable
		}
		request <- req
		return json.RawMessage(`{"status":"ok"}`), nil
	})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	t.Setenv(executionipc.AddressEnv, server.Addr())
	t.Setenv(executionipc.HandleEnv, handle)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var out bytes.Buffer
	args := []string{"env", "exec", "--env", "target", "--workdir", "/src", "--", "printf", "--help"}
	if err := run(ctx, args, &out, nil); err != nil {
		t.Fatal(err)
	}
	select {
	case got = <-request:
	default:
		t.Fatal("execution command did not reach the handler")
	}
	if got.Operation != executionipc.EnvExec || !reflect.DeepEqual(got.Args, args[2:]) || out.String() != "{\"status\":\"ok\"}\n" {
		t.Fatal("execution operation, operands, or output changed")
	}
	if err := run(ctx, []string{"mcp", "list"}, &out, nil); err == nil {
		t.Fatal("expected unavailable error")
	} else {
		var cliErr *toolcli.CLIError
		if !errors.As(err, &cliErr) || cliErr.Target != "mcp" || cliErr.Tool != "list" || cliErr.Issue != "tool operation is unavailable" {
			t.Fatalf("expected structured unavailable error, got %#v (%v)", cliErr, err)
		}
	}
	for _, action := range []string{"read", "edit", "search"} {
		if err := run(ctx, []string{"env", action}, &out, nil); err == nil || !strings.Contains(err.Error(), "unknown subcommand") {
			t.Fatalf("env %s must not be exposed", action)
		}
	}
	t.Setenv(executionipc.HandleEnv, "")
	if err := run(ctx, args, io.Discard, nil); !errors.Is(err, executionipc.ErrExecutionRequired) {
		t.Fatalf("outside an execution: %v", err)
	}
}

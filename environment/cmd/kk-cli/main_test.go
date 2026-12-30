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

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/toolcli"
)

// Exercise the stdout/stderr boundary for a successful bind and malformed arguments.
func TestBindDoesNotExposeCredentials(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	const code, token = "sensitive-bind-code", "sensitive-test-credential"

	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body map[string]string
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil || body["bindCode"] != code || r.URL.RawQuery != "" {
			t.Error("binding code must be sent only in the JSON body")
		}
		_ = json.NewEncoder(w).Encode(map[string]string{
			"deploymentId": e2eDeploymentID, "environmentId": e2eEnvironmentNumber, "environmentName": "Worker", "daemonToken": token,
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
	args := []string{"daemon", "bind", "--studio", server.URL, "--env", e2eSelector}
	if err := run(ctx, args, &stdout, readCode); err != nil {
		t.Fatal(err)
	}
	if stdout.String() != "Environment card bound.\n" || stderr.Len() != 0 {
		t.Fatal("bind should print only a success message when stdin is a pipe")
	}
	for _, operands := range [][]string{{"--studio", server.URL + "/?" + token, "--env", e2eSelector}, {"--" + code}, {"--env", e2eDeploymentID + ".01", "--studio", server.URL}, {"--env", token, "--studio", server.URL}} {
		err := run(ctx, append([]string{"daemon", "bind"}, operands...), &stdout, func() (string, error) {
			t.Fatal("invalid arguments must be rejected before reading the binding code")
			return "", nil
		})
		if err == nil || strings.Contains(err.Error(), code) || strings.Contains(err.Error(), token) {
			t.Fatal("invalid bind arguments must fail with a sanitized error")
		}
	}
}

// The CLI forwards the recognized operation with its flags as name and value operands,
// and prints only the handler result.
func TestExecutionCommands(t *testing.T) {
	registry := new(executionipc.Registry)
	id := executionipc.Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: t.TempDir()}
	handle, _, err := registry.Issue(t.Context(), id)
	if err != nil {
		t.Fatal(err)
	}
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
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	t.Setenv(executionipc.AddressEnv, server.Addr())
	t.Setenv(executionipc.HandleEnv, handle)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	for _, tc := range []struct {
		args []string
		want executionipc.Request
	}{
		{[]string{"--json", "space", "tree", "list"}, executionipc.Request{Operation: executionipc.SpaceList, Args: []string{"--limit", "20"}}},
		{[]string{"--json", "user", "profile", "show"}, executionipc.Request{Operation: "user.show", Args: []string{}}},
		{[]string{"--json", "space", "profile", "show"}, executionipc.Request{Operation: executionipc.SpaceShow, Args: []string{}}},
		{[]string{"--json", "space", "tree", "list", "7", "--from=3"}, executionipc.Request{Operation: executionipc.SpaceList, Args: []string{"7", "--from", "3", "--limit", "20"}}},
		{[]string{"--json", "thread", "branch", "show"}, executionipc.Request{Operation: executionipc.ThreadStatus, Args: []string{}}},
		{[]string{"--json", "thread", "history", "list", "33", "--limit", "1", "--detail"}, executionipc.Request{Operation: executionipc.ThreadHistory, Args: []string{"33", "--detail", "true", "--limit", "1"}}},
		{[]string{"--json", "thread", "history", "export", "9223372036854775807"}, executionipc.Request{Operation: executionipc.SessionExport, Args: []string{"9223372036854775807"}}},
	} {
		var out bytes.Buffer
		if err := run(ctx, tc.args, &out, nil); err != nil {
			t.Fatalf("%v: %v", tc.args, err)
		}
		if got := <-request; !reflect.DeepEqual(got, tc.want) || out.String() != "{\"status\":\"ok\"}\n" {
			t.Fatalf("%v: forwarded %+v, want %+v; output %q", tc.args, got, tc.want, out.String())
		}
	}
	for _, args := range [][]string{{"user", "info"}, {"user", "list"}, {"user", "inspect", "3"}, {"user", "find", "name"}} {
		if err := run(ctx, args, io.Discard, nil); err == nil || !strings.Contains(err.Error(), "unknown subcommand") {
			t.Fatalf("%v: error = %v, want unknown subcommand", args, err)
		}
	}
	for _, args := range [][]string{{"space", "tree", "list", "--limit", "0"}, {"user", "profile", "show", "3"}, {"user", "profile", "show", "--from", "3"}, {"space", "tree", "list", "root"}, {"space", "profile", "show", "0"}, {"space", "profile", "show", "--execution-id", "3"}, {"thread", "history", "export", "-3"}, {"thread", "history", "export", "3", "4"}, {"thread", "branch", "show", "t"}, {"thread", "branch", "show", "--thread", "3"}, {"thread", "history", "list", "--detail=true"}, {"thread", "history", "list", "--from", "4", "--around", "3"}, {"thread", "history", "list", "--limit", "101"}} {
		if err := run(ctx, args, io.Discard, nil); err == nil || !strings.HasPrefix(err.Error(), "usage: kk-cli "+args[0]+" "+args[1]) {
			t.Fatalf("%v: error = %v, want usage", args, err)
		}
	}
	var out bytes.Buffer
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
	if err := run(ctx, []string{"space", "profile", "show"}, io.Discard, nil); !errors.Is(err, executionipc.ErrExecutionRequired) {
		t.Fatalf("outside an execution: %v", err)
	}
}

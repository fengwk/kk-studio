package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/transport"
)

func TestPluginCallUploadsNonStringFileAndOmitsLocalPath(t *testing.T) {
	data := []byte("file payload\n")
	filePath := filepath.Join(t.TempDir(), "private-upload.txt")
	if err := os.WriteFile(filePath, data, 0600); err != nil {
		t.Fatal(err)
	}
	var uploaded []byte
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPut || r.Header.Get("X-Signed") != "yes" {
			t.Errorf("unexpected PUT request: %s, %v", r.Method, r.Header)
		}
		uploaded, _ = io.ReadAll(r.Body)
		w.WriteHeader(http.StatusCreated)
	}))
	defer server.Close()
	policy, err := transport.NewProxyPolicy("")
	if err != nil {
		t.Fatal(err)
	}
	networks := newNetworkRuntimeStore(transport.NewNetworkRuntime(policy))
	defer networks.close()
	identity := executionipc.Identity{ExecutionID: 18, ControlID: 19}
	var phases []protocol.PluginTransferPhase
	var operationIDs []string
	forward := func(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		if request.Operation != executionipc.MCPList || len(request.Args) != 1 || request.Args[0] != "user:team.server" {
			t.Fatalf("schema lookup request = %+v", request)
		}
		return json.RawMessage(`{"server":"user:team.server","tools":[{"name":"send","fileParameters":["file"],"inputSchema":{"type":"object","properties":{"file":{"type":"array","items":{"type":"string"}},"count":{"type":"integer"}}}}]}`), nil
	}
	transfer := func(_ context.Context, _ executionipc.Identity, request executionipc.Request, phase *protocol.PluginTransfer) (json.RawMessage, error) {
		if phase.OperationId == "" {
			phase.OperationId = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
		}
		operationIDs = append(operationIDs, phase.OperationId)
		phases = append(phases, phase.Phase)
		if strings.Contains(strings.Join(request.Args, " "), filePath) {
			t.Fatalf("local path leaked to Studio: %q", request.Args)
		}
		switch phase.Phase {
		case protocol.PluginTransferPhase_PLUGIN_TRANSFER_RESERVE:
			if len(request.Args) != 4 || request.Args[0] != "user:team.server" || request.Args[2] != "send" || !json.Valid([]byte(request.Args[3])) {
				t.Fatalf("reserve arguments = %q", request.Args)
			}
			var metadata pluginFileMetadata
			if err := json.Unmarshal([]byte(request.Args[3]), &metadata); err != nil {
				t.Fatal(err)
			}
			sum := sha256.Sum256(data)
			if metadata.Key != "file" || metadata.Name != "private-upload.txt" || metadata.Size != int64(len(data)) || metadata.SHA256 != hex.EncodeToString(sum[:]) || metadata.MediaType != "text/plain" {
				t.Fatalf("file metadata = %+v", metadata)
			}
			return json.RawMessage(`{"uploads":[{"key":"file","url":"` + server.URL + `","headers":{"X-Signed":"yes"}}]}`), nil
		case protocol.PluginTransferPhase_PLUGIN_TRANSFER_INVOKE:
			if len(request.Args) != 5 || request.Args[0] != "user:team.server" || request.Args[2] != "send" || request.Args[3] != "--count" || request.Args[4] != "3" {
				t.Fatalf("invoke arguments = %#v", request.Args)
			}
			if phase.OperationId == "" {
				t.Fatal("operation id was not assigned by daemon")
			}
			return json.RawMessage(`{"error":false,"contents":[]}`), nil
		default:
			t.Fatalf("unexpected transfer phase %s", phase.Phase)
			return nil, nil
		}
	}
	request := executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"user:team.server", "--tool", "send", "--file", "@" + filePath, "--count", "3"}, Files: map[string]string{"file": filePath}}
	result, err := pluginCallWithTransfers(context.Background(), identity, request, forward, transfer, networks)
	if err != nil || string(result) != `{"error":false,"contents":[]}` {
		t.Fatalf("plugin call result = %s, %v", result, err)
	}
	if string(uploaded) != string(data) {
		t.Fatalf("uploaded bytes = %q", uploaded)
	}
	if len(phases) != 2 || phases[0] != protocol.PluginTransferPhase_PLUGIN_TRANSFER_RESERVE || phases[1] != protocol.PluginTransferPhase_PLUGIN_TRANSFER_INVOKE {
		t.Fatalf("phases = %v", phases)
	}
	if len(operationIDs) != 2 || operationIDs[0] != operationIDs[1] {
		t.Fatalf("operation IDs changed between phases: %v", operationIDs)
	}
}

func TestPluginCallReportsUploadFailureWithoutExecutingTool(t *testing.T) {
	data := []byte("file payload\n")
	filePath := filepath.Join(t.TempDir(), "private-upload.txt")
	if err := os.WriteFile(filePath, data, 0600); err != nil {
		t.Fatal(err)
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.Copy(io.Discard, r.Body)
		w.WriteHeader(http.StatusInternalServerError)
	}))
	defer server.Close()
	policy, err := transport.NewProxyPolicy("")
	if err != nil {
		t.Fatal(err)
	}
	networks := newNetworkRuntimeStore(transport.NewNetworkRuntime(policy))
	defer networks.close()
	var aborted bool
	forward := func(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		if request.Operation != executionipc.MCPList {
			t.Fatalf("unexpected forward request %+v", request)
		}
		return json.RawMessage(`{"server":"user:team.server","tools":[{"name":"send","fileParameters":["file"],"inputSchema":{"type":"object","properties":{"file":{"type":"array","items":{"type":"string"}}}}}]}`), nil
	}
	transfer := func(_ context.Context, _ executionipc.Identity, _ executionipc.Request, phase *protocol.PluginTransfer) (json.RawMessage, error) {
		if phase.OperationId == "" {
			phase.OperationId = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
		}
		switch phase.Phase {
		case protocol.PluginTransferPhase_PLUGIN_TRANSFER_RESERVE:
			return json.RawMessage(`{"uploads":[{"key":"file","url":"` + server.URL + `","headers":{}}]}`), nil
		case protocol.PluginTransferPhase_PLUGIN_TRANSFER_ABORT:
			aborted = true
			return nil, nil
		default:
			t.Fatalf("unexpected transfer phase %s", phase.Phase)
			return nil, nil
		}
	}
	request := executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"user:team.server", "--tool", "send", "--file", "@" + filePath}, Files: map[string]string{"file": filePath}}
	result, err := pluginCallWithTransfers(context.Background(), executionipc.Identity{}, request, forward, transfer, networks)
	if err != nil || string(result) != `{"issue":"plugin input file upload failed; the tool was not executed"}` {
		t.Fatalf("upload failure result = %s, %v", result, err)
	}
	if !aborted {
		t.Fatal("upload failure did not abort the plugin transfer")
	}
}

func TestPluginCallStringFileReadsTextWithoutLeakingPath(t *testing.T) {
	filePath := filepath.Join(t.TempDir(), "private.txt")
	if err := os.WriteFile(filePath, []byte("actual string input\n"), 0600); err != nil {
		t.Fatal(err)
	}
	var called bool
	forward := func(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		if request.Operation == executionipc.MCPList {
			return json.RawMessage(`{"server":"user:server","tools":[{"name":"echo","inputSchema":{"type":"object","properties":{"text":{"type":"string"}}}}]}`), nil
		}
		called = true
		if len(request.Args) != 5 || request.Args[3] != "--text" || request.Args[4] != "actual string input\n" || strings.Contains(request.Args[4], filePath) {
			t.Fatalf("string arg = %#v", request.Args)
		}
		return json.RawMessage(`{"error":false,"contents":[]}`), nil
	}
	transfer := func(context.Context, executionipc.Identity, executionipc.Request, *protocol.PluginTransfer) (json.RawMessage, error) {
		t.Fatal("string schema should not use transfer phases")
		return nil, nil
	}
	result, err := pluginCallWithTransfers(context.Background(), executionipc.Identity{}, executionipc.Request{
		Operation: executionipc.MCPCall, Args: []string{"user:server", "--tool", "echo", "--text", "@" + filePath}, Files: map[string]string{"text": filePath},
	}, forward, transfer, nil)
	if err != nil || !called || string(result) != `{"error":false,"contents":[]}` {
		t.Fatalf("string plugin call = %s, called %v, err %v", result, called, err)
	}
}

func TestPluginTransferArgumentsTreatsStringEnumAsText(t *testing.T) {
	path := filepath.Join(t.TempDir(), "enum.txt")
	if err := os.WriteFile(path, []byte("safe"), 0600); err != nil {
		t.Fatal(err)
	}
	args, files, err := pluginTransferArguments([]string{"--mode", "@" + path}, map[string]string{"mode": path}, json.RawMessage(`{"type":"object","properties":{"mode":{"enum":["safe","fast"]}}}`), nil)
	if err != nil || len(files) != 0 || len(args) != 2 || args[0] != "--mode" || args[1] != "safe" {
		t.Fatalf("enum text argument = %q, files %v, err %v", args, files, err)
	}
}

func TestReadPluginTextRequiresBoundedUTF8(t *testing.T) {
	invalidPath := filepath.Join(t.TempDir(), "invalid.txt")
	if err := os.WriteFile(invalidPath, []byte{0xff}, 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := readPluginText(invalidPath); err == nil {
		t.Fatal("invalid UTF-8 text was accepted")
	}
	largePath := filepath.Join(t.TempDir(), "large.txt")
	if err := os.WriteFile(largePath, make([]byte, (1<<20)+1), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := readPluginText(largePath); err == nil {
		t.Fatal("oversized text was accepted")
	}
}

func TestBestEffortPluginAbortUsesFullIdentifier(t *testing.T) {
	operation := &protocol.PluginTransfer{}
	called := false
	bestEffortPluginAbort(executionipc.Identity{}, []string{"user:team.server", "--tool", "send"}, operation, func(_ context.Context, _ executionipc.Identity, request executionipc.Request, phase *protocol.PluginTransfer) (json.RawMessage, error) {
		called = true
		if request.Operation != executionipc.MCPCall || len(request.Args) != 3 || request.Args[0] != "user:team.server" || request.Args[1] != "--tool" || request.Args[2] != "send" {
			t.Fatalf("abort request = %+v", request)
		}
		if phase.Phase != protocol.PluginTransferPhase_PLUGIN_TRANSFER_ABORT {
			t.Fatalf("abort phase = %s", phase.Phase)
		}
		return nil, nil
	})
	if !called {
		t.Fatal("abort was not sent")
	}
}

func TestPluginDownloadRejectsCorruptBytesWithoutPublishing(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, "wrong")
	}))
	defer server.Close()
	policy, err := transport.NewProxyPolicy("")
	if err != nil {
		t.Fatal(err)
	}
	networks := newNetworkRuntimeStore(transport.NewNetworkRuntime(policy))
	defer networks.close()
	dir := t.TempDir()
	manager, err := temp.Open(dir, "00000000-0000-4000-8000-000000000005", 123)
	if err != nil {
		t.Fatal(err)
	}
	expected := sha256.Sum256([]byte("right"))
	var pending toolDeliveries
	defer func() {
		for _, finish := range pending {
			if err := finish(false); err != nil {
				t.Error(err)
			}
		}
	}()
	path, err := pending.downloadPluginFile(context.Background(), networks, manager, dir, server.URL, nil,
		5, hex.EncodeToString(expected[:]), "text/plain")
	if err == nil || path != "" {
		t.Fatalf("invalid bytes were published: path=%q err=%v", path, err)
	}
	if err := filepath.WalkDir(dir, func(path string, d os.DirEntry, err error) error {
		if err == nil && strings.HasPrefix(d.Name(), "plugin-download") {
			t.Errorf("unexpected materialized artifact: %s", path)
		}
		return err
	}); err != nil {
		t.Fatal(err)
	}
}

func TestPluginCallChecksStatusOnceAfterIndeterminateInvoke(t *testing.T) {
	data := []byte("payload")
	var uploaded []byte
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPut {
			t.Errorf("unexpected upload method: %s", r.Method)
		}
		uploaded, _ = io.ReadAll(r.Body)
		w.WriteHeader(http.StatusOK)
	}))
	defer server.Close()

	var phases []protocol.PluginTransferPhase
	transfer := func(_ context.Context, _ executionipc.Identity, request executionipc.Request, phase *protocol.PluginTransfer) (json.RawMessage, error) {
		phases = append(phases, phase.Phase)
		switch phase.Phase {
		case protocol.PluginTransferPhase_PLUGIN_TRANSFER_RESERVE:
			return json.RawMessage(`{"uploads":[{"key":"file","url":"` + server.URL + `","headers":{}}]}`), nil
		case protocol.PluginTransferPhase_PLUGIN_TRANSFER_INVOKE:
			return nil, errors.New("connection lost")
		case protocol.PluginTransferPhase_PLUGIN_TRANSFER_STATUS:
			if len(request.Args) != 3 || request.Args[0] != "user:server" || request.Args[1] != "--tool" || request.Args[2] != "send" {
				t.Fatalf("status args = %q", request.Args)
			}
			return json.RawMessage(`{"issue":"tool result is unknown; call was not retried"}`), nil
		default:
			t.Fatalf("unexpected phase %s", phase.Phase)
			return nil, nil
		}
	}
	filePath := filepath.Join(t.TempDir(), "payload.txt")
	if err := os.WriteFile(filePath, data, 0600); err != nil {
		t.Fatal(err)
	}
	policy, err := transport.NewProxyPolicy("")
	if err != nil {
		t.Fatal(err)
	}
	networks := newNetworkRuntimeStore(transport.NewNetworkRuntime(policy))
	defer networks.close()
	forward := func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
		return json.RawMessage(`{"server":"user:server","tools":[{"name":"send","fileParameters":["file"],"inputSchema":{"type":"object","properties":{"file":{"type":"string"}}}}]}`), nil
	}
	result, err := pluginCallWithTransfers(context.Background(), executionipc.Identity{}, executionipc.Request{
		Operation: executionipc.MCPCall, Args: []string{"user:server", "--tool", "send", "--file", "@" + filePath}, Files: map[string]string{"file": filePath},
	}, forward, transfer, networks)
	if err != nil || string(result) != `{"issue":"tool result is unknown; call was not retried"}` {
		t.Fatalf("status result = %s, %v", result, err)
	}
	if string(uploaded) != string(data) {
		t.Fatalf("uploaded bytes = %q", uploaded)
	}
	if len(phases) != 3 || phases[0] != protocol.PluginTransferPhase_PLUGIN_TRANSFER_RESERVE || phases[1] != protocol.PluginTransferPhase_PLUGIN_TRANSFER_INVOKE || phases[2] != protocol.PluginTransferPhase_PLUGIN_TRANSFER_STATUS {
		t.Fatalf("phases = %v", phases)
	}
}

func TestParsePluginUploadsRejectsNullOrMissingURL(t *testing.T) {
	files := []pluginFile{{meta: pluginFileMetadata{Key: "file"}}}
	cases := []struct {
		name string
		raw  string
	}{
		{name: "null url", raw: `{"uploads":[{"key":"file","url":null,"headers":{}}]}`},
		{name: "missing url", raw: `{"uploads":[{"key":"file","headers":{}}]}`},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			uploads, err := parsePluginUploads(json.RawMessage(tc.raw), files)
			if err == nil || err.Error() != "invalid signed plugin upload URL" {
				t.Fatalf("parsePluginUploads(%s) = %+v, %v; want invalid signed plugin upload URL error", tc.name, uploads, err)
			}
		})
	}
}

func TestPluginCallRejectsNullOrMissingUploadURL(t *testing.T) {
	cases := []struct {
		name    string
		reserve string
	}{
		{name: "null url", reserve: `{"uploads":[{"key":"file","url":null,"headers":{}}]}`},
		{name: "missing url", reserve: `{"uploads":[{"key":"file","headers":{}}]}`},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			filePath := filepath.Join(t.TempDir(), "payload.txt")
			if err := os.WriteFile(filePath, []byte("payload"), 0600); err != nil {
				t.Fatal(err)
			}
			policy, err := transport.NewProxyPolicy("")
			if err != nil {
				t.Fatal(err)
			}
			networks := newNetworkRuntimeStore(transport.NewNetworkRuntime(policy))
			defer networks.close()

			var phases []protocol.PluginTransferPhase
			forward := func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
				return json.RawMessage(`{"server":"user:server","tools":[{"name":"send","fileParameters":["file"],"inputSchema":{"type":"object","properties":{"file":{"type":"string"}}}}]}`), nil
			}
			transfer := func(_ context.Context, _ executionipc.Identity, _ executionipc.Request, phase *protocol.PluginTransfer) (json.RawMessage, error) {
				phases = append(phases, phase.Phase)
				switch phase.Phase {
				case protocol.PluginTransferPhase_PLUGIN_TRANSFER_RESERVE:
					return json.RawMessage(tc.reserve), nil
				case protocol.PluginTransferPhase_PLUGIN_TRANSFER_ABORT:
					return nil, nil
				default:
					t.Fatalf("unexpected phase %s", phase.Phase)
					return nil, nil
				}
			}

			result, err := pluginCallWithTransfers(context.Background(), executionipc.Identity{}, executionipc.Request{
				Operation: executionipc.MCPCall, Args: []string{"user:server", "--tool", "send", "--file", "@" + filePath}, Files: map[string]string{"file": filePath},
			}, forward, transfer, networks)
			if !errors.Is(err, executionipc.ErrInvalidArguments) || result != nil {
				t.Fatalf("pluginCallWithTransfers = %s, %v; want nil, ErrInvalidArguments", result, err)
			}
			if len(phases) != 2 || phases[0] != protocol.PluginTransferPhase_PLUGIN_TRANSFER_RESERVE || phases[1] != protocol.PluginTransferPhase_PLUGIN_TRANSFER_ABORT {
				t.Fatalf("phases = %v; want [RESERVE, ABORT]", phases)
			}
		})
	}
}

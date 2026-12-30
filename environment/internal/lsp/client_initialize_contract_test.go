package lsp

import (
	"context"
	"encoding/json"
	"reflect"
	"testing"
	"time"
)

func TestProtocol_InitializeManagedTypeScriptOnly(t *testing.T) {
	const id = "typescript-language-server"
	const sdk = "/managed/typescript/lib/tsserver.js"
	for _, tc := range []struct {
		name, id, path string
		want           any
	}{
		{"managed", id, sdk, map[string]any{
			"tsserver":                          map[string]any{"path": sdk, "useSyntaxServer": "never"},
			"disableAutomaticTypingAcquisition": true,
		}},
		{"system", id, "", nil},
		{"other", "gopls", "", nil},
	} {
		t.Run(tc.name, func(t *testing.T) {
			supervisor := &fakeSupervisor{events: make(chan fakeRequest, 4)}
			server := ServerConfig{ID: tc.id, Command: []string{tc.id}, tsserverPath: tc.path}
			client, err := Launch(t.Context(), server, t.TempDir(), "/"+tc.id, supervisor, nil)
			if err != nil {
				t.Fatal(err)
			}
			defer func() {
				if err := client.Stop(time.Second); err != nil {
					t.Error(err)
				}
			}()
			if err := client.Initialize(t.Context(), time.Second); err != nil {
				t.Fatal(err)
			}
			initialize := takeFakeEvent(t, supervisor.events, "initialize")
			var params InitializeParams
			if err := json.Unmarshal(initialize.Params, &params); err != nil {
				t.Fatal(err)
			}
			if !reflect.DeepEqual(params.InitializationOptions, tc.want) {
				t.Fatalf("initializationOptions = %#v, want %#v", params.InitializationOptions, tc.want)
			}
		})
	}
}

// Checks required initialize capability fields and the initialized notification.
func TestProtocol_InitializeContract(t *testing.T) {
	paramsCh := make(chan json.RawMessage, 1)
	events := make(chan fakeRequest, 16)
	supervisor := &fakeSupervisor{initializeParams: paramsCh, events: events}
	client, err := Launch(context.Background(), ServerConfig{ID: "jdtls", Command: []string{"jdtls"}}, t.TempDir(), "/jdtls", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	initializeEvent := takeFakeEvent(t, events, "initialize")
	if _, err := json.Marshal(initializeEvent.Params); err != nil {
		t.Fatal(err)
	}
	initializedEvent := takeFakeEvent(t, events, "initialized")
	if len(events) != 0 {
		t.Fatalf("unexpected post-initialize event: %#v", <-events)
	}
	var initializedParams map[string]any
	if err := json.Unmarshal(initializedEvent.Params, &initializedParams); err != nil || len(initializedParams) != 0 {
		t.Fatalf("initialized params=%s err=%v", initializedEvent.Params, err)
	}
	var params struct {
		ProcessID        int    `json:"processId"`
		RootURI          string `json:"rootUri"`
		WorkspaceFolders []struct {
			Name string `json:"name"`
			URI  string `json:"uri"`
		} `json:"workspaceFolders"`
		Capabilities struct {
			General struct {
				PositionEncodings []string `json:"positionEncodings"`
			} `json:"general"`
			Workspace struct {
				Folders       bool `json:"workspaceFolders"`
				Configuration bool `json:"configuration"`
				ApplyEdit     bool `json:"applyEdit"`
			} `json:"workspace"`
			TextDocument struct {
				Synchronization struct {
					WillSave          bool `json:"willSave"`
					WillSaveWaitUntil bool `json:"willSaveWaitUntil"`
					DidSave           bool `json:"didSave"`
				} `json:"synchronization"`
				Definition struct {
					LinkSupport bool `json:"linkSupport"`
				} `json:"definition"`
			} `json:"textDocument"`
		} `json:"capabilities"`
		InitializationOptions *InitializationClientCapabilities `json:"initializationOptions"`
	}
	select {
	case raw := <-paramsCh:
		if err := json.Unmarshal(raw, &params); err != nil {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("initialize parameters were not observed")
	}
	if params.ProcessID <= 0 || params.RootURI == "" || len(params.WorkspaceFolders) != 1 || params.WorkspaceFolders[0].Name != "workspace" || params.WorkspaceFolders[0].URI != params.RootURI {
		t.Fatalf("initialize root/process fields = %#v", params)
	}
	if len(params.Capabilities.General.PositionEncodings) != 2 || params.Capabilities.General.PositionEncodings[0] != "utf-16" || params.Capabilities.General.PositionEncodings[1] != "utf-8" || !params.Capabilities.Workspace.Folders || params.Capabilities.Workspace.Configuration || params.Capabilities.Workspace.ApplyEdit || params.Capabilities.TextDocument.Synchronization.WillSave || params.Capabilities.TextDocument.Synchronization.WillSaveWaitUntil || !params.Capabilities.TextDocument.Synchronization.DidSave || !params.Capabilities.TextDocument.Definition.LinkSupport {
		t.Fatalf("initialize capability fields = %#v", params.Capabilities)
	}
	if params.InitializationOptions == nil || !params.InitializationOptions.ExtendedClientCapabilities.ClassFileContentsSupport {
		t.Fatalf("jdtls initialization options = %#v", params.InitializationOptions)
	}
	waitForFakeRequest(t, supervisor.process, "initialized")
	if err := client.Stop(time.Millisecond); err != nil {
		t.Fatal(err)
	}
}

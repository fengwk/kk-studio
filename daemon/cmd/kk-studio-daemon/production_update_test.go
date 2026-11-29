package main

import (
	"context"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/http/httputil"
	"net/url"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/native"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"google.golang.org/protobuf/proto"
)

// A failed installer preparation must not disable process-backed capabilities on the live connection.
func TestProductionFailedUpdateResumesProcesses(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	accepted := make(chan net.Conn, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
		connection, err := websocket.Accept(w, request, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
		if err != nil {
			return
		}
		defer connection.Close(websocket.StatusNormalClosure, "")
		select {
		case accepted <- websocket.NetConn(request.Context(), connection, websocket.MessageBinary):
		case <-ctx.Done():
			return
		}
		<-ctx.Done()
	}))
	defer func() {
		cancel()
		server.Close()
	}()

	// Outside the managed install layout: the real runner fails before downloading an installer.
	directory := filepath.Join(t.TempDir(), "daemon")
	if err := native.EnsurePrivateDirectory(directory); err != nil {
		t.Fatal(err)
	}
	configPath := filepath.Join(directory, "daemon.json")
	body := fmt.Sprintf(`{"environmentId":%q,"version":"0","daemonConfig":{"studioUrl":%q}}`, e2eEnvironmentID, server.URL)
	if err := native.WritePrivateFile(configPath, []byte(body)); err != nil {
		t.Fatal(err)
	}
	if err := native.WritePrivateFile(filepath.Join(directory, "daemon.token"), []byte("e2e-test-token\n")); err != nil {
		t.Fatal(err)
	}
	initial, err := config.LoadDaemonConfig(configPath)
	if err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() { done <- (productionRuntime{}).Run(ctx, initial) }()
	stopDaemon := sync.OnceFunc(func() {
		cancel()
		select {
		case err := <-done:
			if err != nil {
				t.Errorf("daemon shutdown: %v", err)
			}
		case <-time.After(5 * time.Second):
			t.Error("daemon did not shut down")
		}
	})
	defer stopDaemon()
	var peer net.Conn
	select {
	case peer = <-accepted:
	case <-ctx.Done():
		t.Fatal("daemon did not connect")
	}
	defer peer.Close()
	transport, writer, response := openControlStream(t, ctx, peer)
	defer transport.CloseIdleConnections()
	defer writer.Close()
	defer response.Body.Close()
	// Stop the daemon while the Studio side of the stream is still open, as the other production
	// tests do, so the daemon closes the connection itself instead of racing a Studio disconnect.
	defer stopDaemon()
	writeControlEnvelope(t, writer, &protocol.Envelope{
		MessageType: protocol.MessageType_SETTINGS, EnvironmentId: proto.String(e2eEnvironmentID),
		Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{ResourceBudgets: &protocol.ResourceBudgets{
			TemporaryResourceTtlSeconds: proto.Int64(60), TemporaryResourceCleanupIntervalSeconds: proto.Int64(60),
		}}},
	})
	writeControlEnvelope(t, writer, &protocol.Envelope{
		MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: proto.String(e2eEnvironmentID),
		Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{
			Version: proto.Int64(1), Config: &protocol.DaemonConfiguration{StudioUrl: server.URL},
		}},
	})
	ready, err := readControlEnvelopeResult(response.Body)
	if err != nil || ready.GetMessageType() != protocol.MessageType_READY {
		t.Fatalf("READY=%v err=%v", ready, err)
	}
	const operationID = "123e4567-e89b-42d3-a456-426614174120"
	writeControlEnvelope(t, writer, &protocol.Envelope{
		MessageType: protocol.MessageType_UPDATE, EnvironmentId: proto.String(e2eEnvironmentID),
		Payload: &protocol.Envelope_Update{Update: &protocol.Update{OperationId: proto.String(operationID), TargetVersion: proto.String("2.0.0")}},
	})
	acceptedReceipt := readProductionUpdateReceipt(t, response.Body).GetUpdateResult()
	if acceptedReceipt.GetOperationId() != operationID || acceptedReceipt.GetPhase() != protocol.UpdatePhase_UPDATE_ACCEPTED {
		t.Fatalf("want UPDATE_ACCEPTED, got %v", acceptedReceipt)
	}
	assertProductionUpdateReceipt(t, readProductionUpdateReceipt(t, response.Body), operationID, "official installer preparation failed; check daemon logs and network")

	result := invokeProtocolCapability(t, writer, response.Body, "123e4567-e89b-42d3-a456-426614174102", "process.exec", fmt.Sprintf(`{"command":"printf resumed","workdir":%q}`, directory), nil)
	var output strings.Builder
	for _, item := range result.GetContents() {
		output.WriteString(item.GetText().GetText())
	}
	if result.GetError() || !strings.Contains(output.String(), "resumed") {
		t.Fatalf("process.exec after UPDATE_FAILED: error=%v output=%q", result.GetError(), output.String())
	}
}

// Verifies cold-start HTTP 426 before any control stream is opened passes the loaded managed
// installation paths and proxy URL to InstallerRunner, while still rejecting unmanaged paths.
func TestProductionColdStart426UsesInitialManagedConfigAndProxy(t *testing.T) {
	upgradeBody, err := proto.Marshal(&protocol.UpgradeRequired{TargetVersion: proto.String("9.9.9")})
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		name              string
		managed           bool
		wantInstallerDial bool
	}{
		{name: "managed installation passes requireManagedInstallation and uses proxy", managed: true, wantInstallerDial: true},
		{name: "unmanaged installation is rejected before installer download", managed: false, wantInstallerDial: false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			home := t.TempDir()
			t.Setenv("HOME", home)
			t.Setenv("USERPROFILE", home)

			studio := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				w.WriteHeader(http.StatusUpgradeRequired)
				_, _ = w.Write(upgradeBody)
			}))
			defer studio.Close()
			studioURL, err := url.Parse(studio.URL)
			if err != nil {
				t.Fatal(err)
			}
			reverseProxy := httputil.NewSingleHostReverseProxy(studioURL)

			var handshakeProxied atomic.Int32
			var installerConnects atomic.Int32
			proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Method == http.MethodConnect {
					if r.Host == "raw.githubusercontent.com:443" {
						installerConnects.Add(1)
					}
					http.Error(w, "blocked external connect in test", http.StatusBadGateway)
					return
				}
				handshakeProxied.Add(1)
				reverseProxy.ServeHTTP(w, r)
			}))
			defer proxy.Close()

			envRoot := filepath.Join(t.TempDir(), "unmanaged")
			if tc.managed {
				envRoot = filepath.Join(home, ".kk-studio", "environments", e2eEnvironmentID)
			}
			libDir := filepath.Join(envRoot, "lib")
			if err := native.EnsurePrivateDirectory(libDir); err != nil {
				t.Fatal(err)
			}
			configPath := filepath.Join(envRoot, "daemon.json")
			body := fmt.Sprintf(
				`{"environmentId":%q,"version":"0","daemonConfig":{"studioUrl":%q,"proxyUrl":%q}}`,
				e2eEnvironmentID, studio.URL, proxy.URL,
			)
			if err := native.WritePrivateFile(configPath, []byte(body)); err != nil {
				t.Fatal(err)
			}
			if err := native.WritePrivateFile(filepath.Join(envRoot, "daemon.token"), []byte("e2e-test-token\n")); err != nil {
				t.Fatal(err)
			}

			initial, err := config.LoadDaemonConfig(configPath)
			if err != nil {
				t.Fatal(err)
			}
			// LoadDaemonConfig binds DistributionDir to os.Executable(); align it to the test layout's lib/.
			initial.DistributionDir = libDir
			if initial.ConfigPath != configPath || initial.ProxyURL == nil || *initial.ProxyURL != proxy.URL {
				t.Fatalf("loaded initial config=%+v", initial)
			}

			ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
			defer cancel()
			err = (productionRuntime{}).Run(ctx, initial)
			if err == nil || !strings.Contains(err.Error(), "daemon requires protocol upgrade") {
				t.Fatalf("Run error = %v, want protocol upgrade failure after 426", err)
			}
			if handshakeProxied.Load() == 0 {
				t.Fatal("cold-start handshake did not use the configured proxyUrl")
			}
			gotInstallerDial := installerConnects.Load() > 0
			if gotInstallerDial != tc.wantInstallerDial {
				t.Fatalf("installer proxy CONNECT count = %d (dialed=%t), want dialed=%t", installerConnects.Load(), gotInstallerDial, tc.wantInstallerDial)
			}
		})
	}
}

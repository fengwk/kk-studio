//go:build linux

package transport

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/localagent"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/flynn/noise"
)

// Java drives real control frames and ACKs across Noise Mux; only the native CLI is fake.
func TestLocalTurnMuxInteropPeer(t *testing.T) {
	addr := os.Getenv("LOCAL_TURN_TEST_ADDR")
	if addr == "" {
		t.Skip("started by MuxAgentTurnCrossLanguageTest")
	}
	node := os.Getenv("KK_LOCALAGENT_TEST_NODE")
	bridgeDir, err := filepath.Abs(os.Getenv("LOCAL_TURN_TEST_BRIDGE_DIR"))
	if err != nil || node == "" || os.Getenv("LOCAL_TURN_TEST_BRIDGE_DIR") == "" {
		t.Fatal("set the Node 24 path and bridge source directory")
	}
	cwd := os.Getenv("LOCAL_TURN_TEST_CWD")
	fixture, err := os.ReadFile(filepath.Join(bridgeDir, "fake-claude.mjs"))
	if err != nil {
		t.Fatal(err)
	}
	cli := filepath.Join(cwd, "claude")
	if err := os.WriteFile(cli, fixture, 0700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("OAR_CLAUDE_BIN", cli)
	t.Setenv("HOME", cwd)
	t.Setenv("TMPDIR", cwd)
	t.Setenv("PATH", cwd+":"+filepath.Dir(node)+":/usr/bin:/bin")
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	defer cancel()
	processes, err := native.NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	host, err := localagent.New(processes, node, filepath.Join(bridgeDir, "dist", "bridge.mjs"), cwd, func() string { return os.Getenv("PATH") })
	if err != nil {
		t.Fatal(err)
	}
	service, err := localagent.NewService(ctx, host, filepath.Join(cwd, "journal"), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 4 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		service.StopAdmission()
		if err := processes.Close(context.Background()); err != nil {
			t.Error(err)
		}
		service.Wait()
	}()
	pinned, err := hex.DecodeString(os.Getenv("LOCAL_TURN_TEST_STUDIO_KEY"))
	if err != nil {
		t.Fatal(err)
	}
	key, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := (&net.Dialer{}).DialContext(ctx, "tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	session, err := mux.Dial(ctx, conn, mux.Config{Noise: &mux.NoiseConfig{StaticKey: key, PeerStatic: pinned}, AuthPayload: []byte("local-turn-fixture")})
	if err != nil {
		t.Fatal(err)
	}
	defer session.Close()
	control, err := session.OpenStream(ctx, "control", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := control.WaitOpen(ctx); err != nil {
		t.Fatal(err)
	}
	capHost, err := capability.NewHost([]capability.Registration{{
		Name: "local-agent", Version: 1,
		Messages: []p.MessageType{
			p.MessageType_EXECUTION_CALL, p.MessageType_LOCAL_TURN_CONTROL, p.MessageType_LOCAL_TURN_RESULT,
		},
		StudioStreams: map[string]capability.StudioStream{
			"agent-turn": {Priority: 1, Serve: AgentTurnHandler(service)},
		},
	}})
	if err != nil {
		t.Fatal(err)
	}
	c := &ControlConnection{session: session, control: control, ctx: ctx, ready: make(chan struct{}), host: capHost,
		business: make(chan *p.Envelope), environmentID: "11111111-1111-4111-8111-111111111111",
		instanceID: "22222222-2222-4222-8222-222222222222", generation: "33333333-3333-4333-8333-333333333333"}
	c.BindLocalTurns(service)
	close(c.ready)
	go c.acceptPeerStreams()
	started := make(chan *p.LocalTurnControl, 1)
	readDone := make(chan error, 1)
	go func() {
		for {
			envelope, err := c.ReceiveBusiness(ctx)
			if err != nil {
				readDone <- err
				return
			}
			if envelope.MessageType != p.MessageType_LOCAL_TURN_CONTROL || envelope.GetEnvironmentId() != c.environmentID {
				readDone <- localagent.ErrJournalGap
				return
			}
			q := envelope.GetLocalTurnControl()
			if err := c.DispatchLocalTurn(q, func(admit func(bool) *p.LocalTurnResult) *p.LocalTurnResult { return admit(true) }); err != nil {
				readDone <- err
				return
			}
			if q.GetStart() != nil {
				started <- q
			}
		}
	}()
	var start *p.LocalTurnControl
	select {
	case start = <-started:
	case err := <-readDone:
		t.Fatal(err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	ticker := time.NewTicker(25 * time.Millisecond)
	defer ticker.Stop()
	for {
		result := service.Control(ctx, localagent.Route{Instance: c.instanceID, Generation: c.generation}, &p.LocalTurnControl{TurnId: start.TurnId, RequestId: "check-fixture-ack", Action: &p.LocalTurnControl_Attach{Attach: &p.LocalTurnAttach{Authorization: start.GetStart().GetAuthorization()}}}, false)
		if result.State == p.LocalTurnState_LOCAL_TURN_EXITED && result.LastCursor > 0 && result.AckedCursor == result.LastCursor {
			return
		}
		select {
		case <-ticker.C:
		case err := <-readDone:
			t.Fatal(err)
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
	}
}

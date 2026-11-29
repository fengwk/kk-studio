package ide

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"sync"
	"testing"

	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
)

// Completed claim and view operations must not leave lock entries behind.
func TestServiceLocksReleaseUnusedKeys(t *testing.T) {
	var s Service
	for i := range 1024 {
		key := strconv.Itoa(i)
		unlockClaim := s.claimLocks.Lock(key)
		unlockView := s.viewLocks.Lock(key)
		unlockView()
		unlockClaim()
	}
	if claims, views := s.claimLocks.Len(), s.viewLocks.Len(); claims != 0 || views != 0 {
		t.Fatalf("retained %d claim locks and %d view locks", claims, views)
	}
}

// Verifies replayClaim reads view fields and snapshot atomically under s.mu without racing
// concurrent CHANGE_DIRECTORY or RESUME mutations on the same view.
func TestReplayClaimAtomicWithConcurrentViewMutations(t *testing.T) {
	base := t.TempDir()
	dirA := filepath.Join(base, "dir-a")
	dirB := filepath.Join(base, "dir-b")
	for _, dir := range []string{dirA, dirB} {
		if err := os.MkdirAll(dir, 0o700); err != nil {
			t.Fatal(err)
		}
	}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999",
		Bridge:           bridge,
		Manager:          &fakeCodeServerManager{},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())

	const (
		viewID = "11111111-1111-4111-8111-111111111111"
		claim0 = "dddddddd-dddd-4ddd-8ddd-000000000000"
	)
	initial := service.HandleCommand(context.Background(), openCommandForTest(dirA, viewID, claim0))
	if !initial.GetOk() {
		t.Fatalf("initial open failed: %v", initial)
	}
	hostCtx, cancelHost := context.WithCancel(context.Background())
	defer cancelHost()
	canonicalA, err := CanonicalDirectory(dirA)
	if err != nil {
		t.Fatal(err)
	}
	var attachHost func(hostIndex int, folder string)
	attachHost = func(hostIndex int, folder string) {
		hostID := fmt.Sprintf("aaaaaaaa-aaaa-4aaa-8aaa-%012d", hostIndex)
		stream, reader := openManualBridgeStream(t, hostCtx, bridge, initial.GetWorkspacePath(), hostID, folder)
		if _, err := reader.ReadString('\n'); err != nil {
			_ = stream.Body.Close()
			return
		}
		go func() {
			defer stream.Body.Close()
			decoder := json.NewDecoder(reader)
			for {
				var cmd struct {
					Op        string `json:"op"`
					Directory string `json:"directory"`
				}
				if err := decoder.Decode(&cmd); err != nil {
					return
				}
				if cmd.Op == "changeDirectory" {
					attachHost(hostIndex+1, cmd.Directory)
					return
				}
			}
		}()
	}
	attachHost(0, canonicalA)

	stop := make(chan struct{})
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		for {
			select {
			case <-stop:
				return
			default:
			}
			reply := service.HandleCommand(context.Background(), openCommandForTest(dirA, viewID, claim0))
			if reply.GetOk() {
				if len(reply.GetViews()) != 1 {
					t.Errorf("replay snapshot views=%d, want 1", len(reply.GetViews()))
					return
				}
				summary := reply.GetViews()[0]
				if reply.GetDirectory() != summary.GetDirectory() || reply.GetBindingEpoch() != summary.GetBindingEpoch() || reply.GetClaimId() != summary.GetClaimId() {
					t.Errorf("torn openReply vs snapshot: reply=(dir=%q epoch=%d claim=%q) summary=(dir=%q epoch=%d claim=%q)",
						reply.GetDirectory(), reply.GetBindingEpoch(), reply.GetClaimId(),
						summary.GetDirectory(), summary.GetBindingEpoch(), summary.GetClaimId())
					return
				}
			}
		}
	}()

	currentEpoch := initial.GetBindingEpoch()
	for i := range 20 {
		targetDir := dirB
		if i%2 == 1 {
			targetDir = dirA
		}
		changed := service.HandleCommand(context.Background(), &protocol.IdeCommand{
			Action:                   protocol.IdeAction_CHANGE_DIRECTORY,
			ViewId:                   stringPointer(viewID),
			BrowserSessionId:         stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
			BindingEpoch:             int64Pointer(currentEpoch),
			Directory:                stringPointer(targetDir),
			ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
		})
		if !changed.GetOk() {
			close(stop)
			wg.Wait()
			t.Fatalf("CHANGE_DIRECTORY iteration %d failed: %v", i, changed)
		}
	}

	resumeClaim := fmt.Sprintf("dddddddd-dddd-4ddd-8ddd-%012d", 1)
	resumed := service.HandleCommand(context.Background(), &protocol.IdeCommand{
		Action:                   protocol.IdeAction_OPEN_VIEW,
		ViewId:                   stringPointer(viewID),
		BrowserSessionId:         stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
		EventNodeId:              stringPointer("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"),
		ConnectionId:             stringPointer("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"),
		ClaimId:                  stringPointer(resumeClaim),
		Mode:                     protocol.IdeOpenMode_RESUME,
		ExpectedBindingEpoch:     int64Pointer(currentEpoch),
		ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	})
	close(stop)
	wg.Wait()
	if !resumed.GetOk() {
		t.Fatalf("RESUME failed: %v", resumed)
	}
}

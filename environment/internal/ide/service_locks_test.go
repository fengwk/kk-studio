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
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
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
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, ServiceOptions{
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
	hostCtx, cancelHost := context.WithTimeout(t.Context(), 30*time.Second)
	defer cancelHost()
	canonicalA, err := CanonicalDirectory(dirA)
	if err != nil {
		t.Fatal(err)
	}
	openHost := func(hostIndex int, folder string) (func(), *json.Decoder) {
		hostID := fmt.Sprintf("aaaaaaaa-aaaa-4aaa-8aaa-%012d", hostIndex)
		stream, reader := openManualBridgeStream(t, hostCtx, bridge, initial.GetViewId(), hostID, folder)
		closeStream := func() { _ = stream.Body.Close() }
		return closeStream, json.NewDecoder(reader)
	}
	closeHost, decoder := openHost(0, canonicalA)
	defer func() { closeHost() }()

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
	defer func() {
		close(stop)
		wg.Wait()
	}()

	requireReplay := func(command *protocol.IdeCommand, directory string, epoch int64) {
		t.Helper()
		reply := service.HandleCommand(hostCtx, command)
		if !reply.GetOk() || len(reply.GetViews()) != 1 || reply.GetDirectory() != directory || reply.GetBindingEpoch() != epoch || reply.GetClaimId() != command.GetClaimId() {
			t.Fatalf("unexpected claim replay: %v", reply)
		}
		summary := reply.GetViews()[0]
		if summary.GetDirectory() != directory || summary.GetBindingEpoch() != epoch || summary.GetClaimId() != command.GetClaimId() {
			t.Fatalf("unexpected replay summary: %v", summary)
		}
	}
	original := openCommandForTest(dirA, viewID, claim0)
	currentEpoch := initial.GetBindingEpoch()
	requireReplay(original, canonicalA, currentEpoch)
	for i := range 20 {
		targetDir := dirB
		if i%2 == 1 {
			targetDir = dirA
		}
		changeDone := make(chan *protocol.IdeResult, 1)
		go func() {
			changeDone <- service.HandleCommand(hostCtx, &protocol.IdeCommand{
				Action:                   protocol.IdeAction_CHANGE_DIRECTORY,
				ViewId:                   stringPointer(viewID),
				BrowserSessionId:         stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
				BindingEpoch:             int64Pointer(currentEpoch),
				Directory:                stringPointer(targetDir),
				ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
			})
		}()
		var cmd struct {
			Op        string `json:"op"`
			Directory string `json:"directory"`
		}
		if err := decoder.Decode(&cmd); err != nil || cmd.Op != "changeDirectory" {
			t.Fatalf("CHANGE_DIRECTORY iteration %d: got command %+v, error %v", i, cmd, err)
		}
		if i == 0 {
			requireReplay(original, canonicalA, currentEpoch)
		}
		// Read the replacement stream before proceeding; the mutation can commit before HTTP flushes it.
		closePreviousHost := closeHost
		closeHost, decoder = openHost(i+1, cmd.Directory)
		closePreviousHost()
		if changed := <-changeDone; !changed.GetOk() {
			t.Fatalf("CHANGE_DIRECTORY iteration %d failed: %v", i, changed)
		}
		requireReplay(original, cmd.Directory, currentEpoch)
	}

	expireBindingAuthorityForResume(t, service, viewID)
	resumeClaim := fmt.Sprintf("dddddddd-dddd-4ddd-8ddd-%012d", 1)
	requireReplay(original, canonicalA, currentEpoch)
	resume := &protocol.IdeCommand{
		Action: protocol.IdeAction_OPEN_VIEW, ActorId: int64Pointer(7),
		ViewId:                   stringPointer(viewID),
		BrowserSessionId:         stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
		EventNodeId:              stringPointer("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"),
		ConnectionId:             stringPointer("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"),
		ClaimId:                  stringPointer(resumeClaim),
		Mode:                     protocol.IdeOpenMode_RESUME,
		ExpectedBindingEpoch:     int64Pointer(currentEpoch),
		ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	}
	resumed := service.HandleCommand(hostCtx, resume)
	if !resumed.GetOk() || resumed.GetBindingEpoch() <= currentEpoch {
		t.Fatalf("RESUME failed: %v", resumed)
	}
	if stale := service.HandleCommand(hostCtx, original); stale.GetOk() || stale.GetCode() != "STALE_BINDING" {
		t.Fatalf("superseded claim replay: %v", stale)
	}
	requireReplay(resume, canonicalA, resumed.GetBindingEpoch())
}

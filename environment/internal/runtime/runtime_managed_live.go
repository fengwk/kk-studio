package runtime

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/update"
)

type managedControl interface {
	ConfirmManagedControl(context.Context, *protocol.Envelope) (string, error)
}

func (r *Runtime) managedDataDir() string {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.config.DataDir
}

func (r *Runtime) managedUpdatePending() bool {
	return update.ManagedPending(r.managedDataDir())
}

// managedLiveLoop polls the durable installer state. It never refreshes a mark
// from process uptime, from a successful local write alone, or across generations.
func (r *Runtime) managedLiveLoop(ctx context.Context) {
	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()
	var sentGeneration uint64
	var sentOperation string
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		r.mu.RLock()
		active, ready, dataDir := r.connection, r.authorityReady && r.ready, r.config.DataDir
		r.mu.RUnlock()
		if !ready || active == nil || dataDir == "" {
			continue
		}
		if update.ManagedPending(dataDir) {
			r.confirmManagedLive(ctx, active, dataDir)
			continue
		}
		if r.updateIsHeld() {
			// The launching runtime's watcher owns its in-memory operation.
			continue
		}
		receipt, ok := update.ManagedRollback(dataDir)
		if !ok || (active.generation == sentGeneration && receipt.Command.OperationID == sentOperation) {
			continue
		}
		frame := &protocol.Envelope{MessageType: protocol.MessageType_UPDATE_RESULT,
			EnvironmentId: stringPtr(r.options.EnvironmentID), Payload: &protocol.Envelope_UpdateResult{
				UpdateResult: &protocol.UpdateResult{OperationId: stringPtr(receipt.Command.OperationID), Phase: protocol.UpdatePhase_UPDATE_FAILED, Message: stringPtr(receipt.Message)},
			}}
		r.sendMu.Lock()
		if r.isActiveConnection(active) && r.writeControlFrame(ctx, active, frame) == nil {
			sentGeneration, sentOperation = active.generation, receipt.Command.OperationID
		}
		r.sendMu.Unlock()
	}
}

func (r *Runtime) confirmManagedLive(ctx context.Context, active *activeConnection, dataDir string) {
	control, ok := active.connection.(managedControl)
	if !ok {
		return
	}
	probeCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	frame := &protocol.Envelope{MessageType: protocol.MessageType_RUNTIME_STATUS,
		EnvironmentId: stringPtr(r.options.EnvironmentID), Payload: &protocol.Envelope_RuntimeStatus{
			RuntimeStatus: &protocol.RuntimeStatus{RuntimeStatus: r.runtimeSnapshot()},
		}}
	generation, err := control.ConfirmManagedControl(probeCtx, frame)
	if err != nil || generation == "" {
		return
	}
	r.mu.RLock()
	if r.connection != active || !r.authorityReady || !r.ready || ctx.Err() != nil {
		r.mu.RUnlock()
		return
	}
	body := fmt.Appendf(nil, "%s %d %s %d\n", r.options.DaemonVersion, os.Getpid(), generation, time.Now().Unix())
	err = native.WritePrivateFile(filepath.Join(dataDir, ".work", "managed-live"), body)
	r.mu.RUnlock()
	if err != nil && r.options.ReportError != nil {
		r.options.ReportError(err)
	}
}

// Called under mu while detaching the current READY generation. If removal
// fails, the installer still requires new acknowledgement before committing.
func (r *Runtime) invalidateManagedLiveLocked() {
	if r.config.DataDir == "" {
		return
	}
	root, err := os.OpenRoot(r.config.DataDir)
	if err == nil {
		defer root.Close()
		_ = root.Remove(".work/managed-live")
	}
}
